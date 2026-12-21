package com.admin.service;

import com.admin.common.dto.GostDto;
import com.admin.common.utils.ForwardLocks;
import com.admin.common.utils.GostUtil;
import com.admin.entity.Forward;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.ForwardMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.mapper.UserMapper;
import com.admin.mapper.UserTunnelMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.util.Objects;

@Service
@Slf4j
@RequiredArgsConstructor
public class QuotaEnforcer {
    private final ForwardMapper forwards;
    private final TunnelMapper tunnels;
    private final UserMapper users;
    private final UserTunnelMapper grants;
    private final RelayDeploy deploy;

    private boolean expired(Long end) {
        return end != null && end <= System.currentTimeMillis();
    }

    private int usage(long in, long out, long gb) {
        return BigInteger.valueOf(in).add(BigInteger.valueOf(out)).compareTo(BigInteger.valueOf(gb).shiftLeft(30));
    }

    private boolean blocked(User user) {
        return user != null && user.getRoleId() != 0 && (user.getStatus() != 1 || expired(user.getExpTime())
                || usage(user.getInFlow(), user.getOutFlow(), user.getFlow()) > 0);
    }

    private boolean blocked(UserTunnel grant) {
        return grant != null && (grant.getStatus() != 1 || expired(grant.getExpTime())
                || usage(grant.getInFlow(), grant.getOutFlow(), grant.getFlow()) >= 0);
    }

    public void check(long userId, Integer grantId) {
        Integer tunnelId = null;
        if (!blocked(users.selectById(userId))) {
            if (grantId == null) {
                return;
            }
            UserTunnel grant = grants.selectById(grantId);
            if (!blocked(grant) || grant.getUserId().longValue() != userId) {
                return;
            }
            tunnelId = grant.getTunnelId();
        }
        var query = new QueryWrapper<Forward>().select("id").eq("user_id", userId).ne("status", 0);
        if (tunnelId != null) {
            query.eq("tunnel_id", tunnelId);
        }
        for (Forward row : forwards.selectList(query)) {
            checkForward(row.getId());
        }
    }

    public void checkForward(long forwardId) {
        RelayUpgrade.enforceWhenStable(() -> checkStable(forwardId));
    }

    private void checkStable(long forwardId) {
        synchronized (ForwardLocks.of(forwardId)) {
            Forward forward = forwards.selectById(forwardId);
            if (forward == null || Objects.equals(forward.getStatus(), 0)) {
                return;
            }
            User owner = users.selectById(forward.getUserId());
            if (owner == null || owner.getRoleId() == 0) {
                return;
            }
            UserTunnel grant = grants.selectOne(new QueryWrapper<UserTunnel>()
                    .eq("user_id", forward.getUserId()).eq("tunnel_id", forward.getTunnelId()).last("LIMIT 1"));
            if (grant == null || (!blocked(owner) && !blocked(grant))) {
                return;
            }
            Tunnel tunnel = tunnels.selectById(forward.getTunnelId());
            if (tunnel == null) {
                return;
            }
            String name = forwardId + "_" + forward.getUserId() + "_" + grant.getId();
            boolean entry = RelayPaths.managed(tunnel) ? deploy.pauseAll(tunnel, name)
                    : GostUtil.pauseEntryConfirmed(tunnel.getInNodeId(), name);
            boolean exit = true;
            if (Objects.equals(tunnel.getType(), 2) && !RelayPaths.managed(tunnel)) {
                GostDto reply = GostUtil.PauseRemoteService(tunnel.getOutNodeId(), name);
                exit = GostUtil.pauseConfirmed(reply, name + "_tls");
            }
            if (entry && exit) {
                forwards.update(null, new UpdateWrapper<Forward>().eq("id", forwardId)
                        .eq("tunnel_id", forward.getTunnelId()).set("status", 0));
            } else {
                log.warn("转发 {} 暂停未确认，入口 {}，出口 {}", forwardId, entry, exit);
            }
        }
    }
}
