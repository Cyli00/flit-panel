package com.admin.controller;

import com.admin.common.dto.FlowDto;
import com.admin.common.dto.GostConfigDto;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.agent.AgentIdentity;
import org.springframework.http.ResponseEntity;
import com.admin.common.utils.GostUtil;
import com.admin.common.dto.GostDto;
import com.admin.common.utils.ForwardLocks;
import com.admin.entity.*;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.web.bind.annotation.*;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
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
    private static final long BYTES_TO_GB = 1024L * 1024L * 1024L;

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

        // 7. 检查和服务暂停操作
        String name = buildServiceName(forwardId, userId, userTunnelId);
        if (!Objects.equals(userTunnelId, DEFAULT_USER_TUNNEL_ID)) { // 非管理员的转发需要检测流量限制
            checkUserRelatedLimits(userId, name);
            checkUserTunnelRelatedLimits(userTunnelId, name, userId);
        }

        return ResponseEntity.ok(SUCCESS_RESPONSE);
    }

    private void checkUserRelatedLimits(String userId, String name) {

        // 重新查询用户以获取最新的流量数据
        User updatedUser = userService.getById(userId);
        if (updatedUser == null) return;

        // 检查用户总流量限制
        long userFlowLimit = updatedUser.getFlow() * BYTES_TO_GB;
        long userCurrentFlow = updatedUser.getInFlow() + updatedUser.getOutFlow();
        if (userFlowLimit < userCurrentFlow) {
            pauseAllUserServices(userId, name);
            return;
        }

        // 检查用户到期时间
        if (updatedUser.getExpTime() != null && updatedUser.getExpTime() <= new Date().getTime()) {
            pauseAllUserServices(userId, name);
            return;
        }

        // 检查用户状态
        if (updatedUser.getStatus() != 1) {
            pauseAllUserServices(userId, name);
        }
    }

    public void pauseAllUserServices(String userId, String name) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("user_id", userId));
        pauseService(forwardList, name);
    }

    public void checkUserTunnelRelatedLimits(String userTunnelId, String name, String userId) {

        UserTunnel userTunnel = userTunnelService.getById(userTunnelId);
        if (userTunnel == null) return;
        long flow = userTunnel.getInFlow() + userTunnel.getOutFlow();
        if (flow >= userTunnel.getFlow() *  BYTES_TO_GB) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
            return;
        }

        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= System.currentTimeMillis()) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
            return;
        }

        if (userTunnel.getStatus() != 1) {
            pauseSpecificForward(userTunnel.getTunnelId(), name, userId);
        }


    }

    private void pauseSpecificForward(Integer tunnelId, String name, String userId) {
        List<Forward> forwardList = forwardService.list(new QueryWrapper<Forward>().eq("tunnel_id", tunnelId).eq("user_id", userId));
        pauseService(forwardList, name);
    }

    public void pauseService(List<Forward> forwardList, String name) {
        for (Forward listed : forwardList) {
            synchronized (ForwardLocks.of(listed.getId())) {
                // 拿锁后重新读取，避免用列表里的旧数据覆盖并发编辑的结果
                Forward forward = forwardService.getById(listed.getId());
                if (forward == null) {
                    continue;
                }
                Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
                if (tunnel != null) {
                    // 每条转发在节点上的服务名都不同（转发ID_用户ID_用户隧道ID），
                    // 必须按这条转发自己的信息拼接，不能复用触发告警的那一条的 name
                    String serviceName = buildServiceNameForForward(forward);
                    GostDto inResult = GostUtil.PauseService(tunnel.getInNodeId(), serviceName);
                    GostDto outResult = null;
                    if (tunnel.getType() == 2) {
                        outResult = GostUtil.PauseRemoteService(tunnel.getOutNodeId(), serviceName);
                    }
                    // 节点离线或执行失败时不改状态：库里仍是运行中，节点下次上报流量时会再次触发暂停
                    if (!isPauseApplied(inResult) || (outResult != null && !isPauseApplied(outResult))) {
                        log.warn("超限暂停转发 {} 失败：入口[{}] 出口[{}]，保持原状态等待下次重试", forward.getId(),
                                inResult == null ? null : inResult.getMsg(),
                                outResult == null ? "-" : outResult.getMsg());
                        continue;
                    }
                }
                forwardService.update(new UpdateWrapper<Forward>().set("status", 0).eq("id", forward.getId()));
            }
        }
    }

    /**
     * 节点返回 OK，或服务本来就不存在（节点上没有就谈不上还在转发）都算暂停生效
     */
    private boolean isPauseApplied(GostDto result) {
        if (result == null || result.getMsg() == null) {
            return false;
        }
        return "OK".equals(result.getMsg()) || result.getMsg().contains("not found");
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
