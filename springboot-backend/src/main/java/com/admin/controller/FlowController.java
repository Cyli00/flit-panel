package com.admin.controller;

import com.admin.common.dto.FlowDto;
import com.admin.service.QuotaEnforcer;
import com.admin.common.dto.GostConfigDto;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.agent.AgentIdentity;
import org.springframework.http.ResponseEntity;
import com.admin.entity.*;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.web.bind.annotation.*;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流量上报控制器
 * 处理节点上报的流量数据，更新用户和隧道的流量统计
 * <p>
 * 主要功能：
 * 1. 接收并处理节点上报的流量数据
 * 2. 更新转发、用户和隧道的流量统计
 * 3. 检查用户总流量限制，超限时暂停所有服务
 * 4. 检查隧道流量限制，超限时暂停对应服务
 * 5. 检查用户到期时间，到期时暂停所有服务
 * 6. 检查隧道权限到期时间，到期时暂停对应服务
 * 7. 检查用户状态，状态不为1时暂停所有服务
 * 8. 检查转发状态，状态不为1时暂停对应转发
 * 9. 检查用户隧道权限状态，状态不为1时暂停对应转发
 * <p>
 * 并发安全解决方案：
 * 1. 使用UpdateWrapper进行数据库层面的原子更新操作，避免读取-修改-写入的竞态条件
 * 2. 使用synchronized锁确保同一用户/隧道的流量更新串行执行
 * 3. 这样可以避免相同用户相同隧道不同转发同时上报时流量统计丢失的问题
 */
@RestController
@RequestMapping("/flow")
@CrossOrigin
@Slf4j
public class FlowController extends BaseController {

    // 常量定义
    private static final String SUCCESS_RESPONSE = "ok";
    private static final String DEFAULT_USER_TUNNEL_ID = "0";
    @Resource
    private QuotaEnforcer quotaEnforcer;

    // 用于同步相同用户和隧道的流量更新操作
    private static final ConcurrentHashMap<String, Object> USER_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> TUNNEL_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> FORWARD_LOCKS = new ConcurrentHashMap<>();

    @Resource
    CheckGostConfigAsync checkGostConfigAsync;

    @PostMapping("/config")
    public ResponseEntity<String> config(@RequestBody String rawData,
                                         @RequestAttribute(AgentIdentity.ATTRIBUTE) AgentIdentity identity) {
        GostConfigDto config;
        try {
            config = JSON.parseObject(identity.decode(rawData), GostConfigDto.class);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if (config == null) {
            return ResponseEntity.badRequest().build();
        }
        checkGostConfigAsync.cleanNodeConfigs(Long.toString(identity.nodeId()), config);
        return ResponseEntity.ok(SUCCESS_RESPONSE);
    }

    @RequestMapping("/test")
    public String test() {
        return "test";
    }

    @PostMapping("/upload")
    public ResponseEntity<String> uploadFlowData(@RequestBody String rawData,
                                                 @RequestAttribute(AgentIdentity.ATTRIBUTE) AgentIdentity identity) {
        FlowDto report;
        try {
            report = JSON.parseObject(identity.decode(rawData), FlowDto.class);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if (report == null || report.getN() == null || report.getU() == null || report.getD() == null
                || report.getD() < 0 || report.getU() < 0) {
            return ResponseEntity.badRequest().build();
        }
        if ("web_api".equals(report.getN())) {
            return ResponseEntity.ok(SUCCESS_RESPONSE);
        }
        if (!report.getN().matches("[1-9][0-9]{0,17}_[1-9][0-9]{0,17}_[0-9]{1,18}(_(tcp|udp|tls))?")) {
            return ResponseEntity.badRequest().build();
        }
        return processFlowData(report, identity.nodeId());
    }

    /**
     * 处理流量数据的核心逻辑
     */
    private ResponseEntity<String> processFlowData(FlowDto flowDataList, long nodeId) {
        String[] serviceIds = parseServiceName(flowDataList.getN());
        String forwardId = serviceIds[0];
        String userId = serviceIds[1];
        String userTunnelId = serviceIds[2];

        Forward forward = forwardService.getById(forwardId);

        if (forward == null || !forward.getUserId().toString().equals(userId)) {
            return ResponseEntity.status(403).build();
        }
        Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
        boolean exit = flowDataList.getN().endsWith("_tls");
        if (tunnel == null || (exit && !Objects.equals(tunnel.getType(), 2))
                || !Objects.equals(exit ? tunnel.getOutNodeId() : tunnel.getInNodeId(), nodeId)
                || !buildServiceNameForForward(forward).equals(buildServiceName(forwardId, userId, userTunnelId))) {
            return ResponseEntity.status(403).build();
        }
        int flowType = tunnel.getFlow();

        //  处理流量倍率及单双向计算
        FlowDto flowStats = filterFlowData(flowDataList, forward, flowType);

        // 先更新所有流量统计 - 确保流量数据的一致性
        updateForwardFlow(forwardId, flowStats);
        updateUserFlow(userId, flowStats);
        updateUserTunnelFlow(userTunnelId, flowStats);

        if (!DEFAULT_USER_TUNNEL_ID.equals(userTunnelId)) {
            quotaEnforcer.check(forward.getUserId(), Integer.valueOf(userTunnelId));
        }
        return ResponseEntity.ok(SUCCESS_RESPONSE);
    }

    /**
     * 与 ForwardServiceImpl.buildServiceName 保持一致：没有用户隧道记录（管理员转发）时用户隧道ID为 0
     */
    private String buildServiceNameForForward(Forward forward) {
        UserTunnel userTunnel = userTunnelService.getOne(new QueryWrapper<UserTunnel>()
                .eq("user_id", forward.getUserId())
                .eq("tunnel_id", forward.getTunnelId())
                .last("LIMIT 1"));
        String userTunnelId = userTunnel != null ? String.valueOf(userTunnel.getId()) : DEFAULT_USER_TUNNEL_ID;
        return buildServiceName(String.valueOf(forward.getId()), String.valueOf(forward.getUserId()), userTunnelId);
    }

    private FlowDto filterFlowData(FlowDto flowDto, Forward forward, int flowType) {
        if (forward != null) {
            Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
            if (tunnel != null) {
                BigDecimal trafficRatio = tunnel.getTrafficRatio();

                BigDecimal originalD = BigDecimal.valueOf(flowDto.getD());
                BigDecimal originalU = BigDecimal.valueOf(flowDto.getU());

                BigDecimal newD = originalD.multiply(trafficRatio);
                BigDecimal newU = originalU.multiply(trafficRatio);

                flowDto.setD(newD.longValue() * flowType);
                flowDto.setU(newU.longValue() * flowType);
            }
        }
        return flowDto;
    }

    private void updateForwardFlow(String forwardId, FlowDto flowStats) {
        // 对相同转发的流量更新进行同步，避免并发覆盖
        synchronized (getForwardLock(forwardId)) {
            UpdateWrapper<Forward> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", forwardId);
            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());

            forwardService.update(null, updateWrapper);
        }
    }

    private void updateUserFlow(String userId, FlowDto flowStats) {
        // 对相同用户的流量更新进行同步，避免并发覆盖
        synchronized (getUserLock(userId)) {
            UpdateWrapper<User> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", userId);

            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());

            userService.update(null, updateWrapper);
        }
    }

    private void updateUserTunnelFlow(String userTunnelId, FlowDto flowStats) {
        if (Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) {
            return; // 默认隧道不需要更新，返回成功
        }

        // 对相同用户隧道的流量更新进行同步，避免并发覆盖
        synchronized (getTunnelLock(userTunnelId)) {
            UpdateWrapper<UserTunnel> updateWrapper = new UpdateWrapper<>();
            updateWrapper.eq("id", userTunnelId);
            updateWrapper.setSql("in_flow = in_flow + " + flowStats.getD());
            updateWrapper.setSql("out_flow = out_flow + " + flowStats.getU());
            userTunnelService.update(null, updateWrapper);
        }
    }

    private Object getUserLock(String userId) {
        return USER_LOCKS.computeIfAbsent(userId, k -> new Object());
    }

    private Object getTunnelLock(String userTunnelId) {
        return TUNNEL_LOCKS.computeIfAbsent(userTunnelId, k -> new Object());
    }

    private Object getForwardLock(String forwardId) {
        return FORWARD_LOCKS.computeIfAbsent(forwardId, k -> new Object());
    }

    private String[] parseServiceName(String serviceName) {
        return serviceName.split("_");
    }

    private String buildServiceName(String forwardId, String userId, String userTunnelId) {
        return forwardId + "_" + userId + "_" + userTunnelId;
    }
}
