package com.admin.service.impl;

import com.admin.common.dto.UserTunnelDto;
import com.admin.common.dto.UserTunnelQueryDto;
import com.admin.common.dto.UserTunnelUpdateDto;
import com.admin.common.dto.UserTunnelWithDetailDto;
import com.admin.common.lang.R;
import com.admin.entity.UserTunnel;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.TunnelService;
import com.admin.service.UserTunnelService;
import com.admin.service.ForwardService;
import com.admin.service.RelayDeploy;
import com.admin.service.RelayPaths;
import com.admin.service.RelayUpgrade;
import com.admin.mapper.SpeedLimitMapper;
import org.springframework.transaction.support.TransactionTemplate;
import com.admin.entity.Forward;
import com.admin.entity.Tunnel;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * <p>
 * 用户隧道权限服务实现类
 * 提供用户隧道权限的分配、查询、更新和删除功能
 * 支持流量限制、数量限制、过期时间和限速规则的管理
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Service
public class UserTunnelServiceImpl extends ServiceImpl<UserTunnelMapper, UserTunnel> implements UserTunnelService {

    // ========== 常量定义 ==========
    
    /** 成功响应消息 */
    private static final String SUCCESS_ASSIGN_MSG = "用户隧道权限分配成功";
    private static final String SUCCESS_REMOVE_MSG = "用户隧道权限删除成功";
    private static final String SUCCESS_UPDATE_MSG = "用户隧道权限更新成功";
    
    /** 错误响应消息 */
    private static final String ERROR_ASSIGN_FAILED = "用户隧道权限分配失败";
    private static final String ERROR_PERMISSION_EXISTS = "该用户已拥有此隧道权限";
    private static final String ERROR_PERMISSION_NOT_FOUND = "未找到对应的用户隧道权限记录";
    private static final String ERROR_USER_TUNNEL_NOT_EXISTS = "用户隧道权限不存在";
    private static final String ERROR_UPDATE_FAILED = "用户隧道权限更新失败";

    // ========== 依赖注入 ==========
    
    @Autowired
    @Lazy
    private ForwardService forwardService;
    
    @Autowired
    @Lazy
    private TunnelService tunnelService;
    
    @Autowired
    private RelayDeploy deploy;

    @Autowired
    private RelayPaths paths;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private SpeedLimitMapper limits;

    // ========== 公共接口实现 ==========

    /**
     * 分配用户隧道权限
     * 检查权限是否已存在，避免重复分配
     * 
     * @param userTunnelDto 用户隧道权限分配数据传输对象
     * @return 分配结果响应
     */
    @Override
    public R assignUserTunnel(UserTunnelDto userTunnelDto) {
        // 1. 检查权限是否已存在
        if (isUserTunnelPermissionExists(userTunnelDto.getUserId(), userTunnelDto.getTunnelId())) {
            return R.err(ERROR_PERMISSION_EXISTS);
        }
        
        // 2. 创建用户隧道权限实体并保存
        UserTunnel userTunnel = buildUserTunnelEntity(userTunnelDto);
        // 设置默认状态为启用
        userTunnel.setStatus(1);
        boolean success = this.save(userTunnel);
        
        if (success) {
            return R.ok(SUCCESS_ASSIGN_MSG);
        }
        
        return R.err(ERROR_ASSIGN_FAILED);
    }

    /**
     * 获取用户隧道权限列表
     * 通过连表查询获取用户隧道权限及隧道详细信息
     * 
     * @param queryDto 用户隧道权限查询数据传输对象
     * @return 用户隧道权限详情列表响应
     */
    @Override
    public R getUserTunnelList(UserTunnelQueryDto queryDto) {
        List<UserTunnelWithDetailDto> userTunnelDetails = getUserTunnelDetailsFromDatabase(queryDto.getUserId());
        return R.ok(userTunnelDetails);
    }

    /**
     * 删除用户隧道权限
     * 
     * @param id 用户隧道权限ID
     * @return 删除结果响应
     */
    @Override
    public R removeUserTunnel(Integer id) {
        return RelayUpgrade.exclusive(() -> {
            var grant = getById(id);
            if (grant == null) return R.err(ERROR_PERMISSION_NOT_FOUND);
            paths.checkCleanupNodes(grant.getUserId(), grant.getTunnelId());
            var forwards = forwards(grant);
            Tunnel tunnel = tunnelService.getById(grant.getTunnelId());
            if (RelayPaths.managed(tunnel)) {
                var names = new LinkedHashMap<String,Forward>();
                for (var f : forwards) names.put(f.getId() + "_" + f.getUserId() + "_" + id, f);
                return deploy.remove(names, tunnel, grant.getSpeedId(), () -> transactions.execute(tx -> {
                    if ((!forwards.isEmpty() && !forwardService.removeByIds(forwards.stream().map(Forward::getId).toList()))
                            || !removeById(id)) {
                        tx.setRollbackOnly();
                        return R.err("删除权限失败");
                    }
                    return R.ok(SUCCESS_REMOVE_MSG);
                }));
            }
            for (var f : forwards) {
                R result = forwardService.deleteForward(f.getId());
                if (result.getCode() != 0) return result;
            }
            return removeById(id) ? R.ok(SUCCESS_REMOVE_MSG) : R.err(ERROR_PERMISSION_NOT_FOUND);
        });
    }


    /**
     * 更新用户隧道权限
     * 支持更新流量限制、数量限制、流量重置时间、过期时间和限速规则
     * 
     * @param updateDto 用户隧道权限更新数据传输对象
     * @return 更新结果响应
     */
    @Override
    public R updateUserTunnel(UserTunnelUpdateDto updateDto) {
        return RelayUpgrade.exclusive(() -> {
            var grant = getById(updateDto.getId());
            if (grant == null) return R.err(ERROR_USER_TUNNEL_NOT_EXISTS);
            Supplier<R> save = () -> update(new UpdateWrapper<UserTunnel>().eq("id", grant.getId())
                    .set("flow", updateDto.getFlow()).set("num", updateDto.getNum())
                    .set("flow_reset_time", updateDto.getFlowResetTime()).set("exp_time", updateDto.getExpTime())
                    .set("status", updateDto.getStatus()).set("speed_id", updateDto.getSpeedId()))
                    ? R.ok(SUCCESS_UPDATE_MSG) : R.err(ERROR_UPDATE_FAILED);
            Integer limit = updateDto.getSpeedId();
            if (Objects.equals(grant.getSpeedId(), limit)) return save.get();
            var tunnel = tunnelService.getById(grant.getTunnelId());
            if (tunnel == null) return R.err("隧道不存在");
            if (limit != null) {
                var rule = limits.selectById(limit);
                if (rule == null || !tunnel.getId().equals(rule.getTunnelId())) return R.err("请选择当前隧道的限速规则");
            }
            return deploy.changeLimit(forwards(grant), tunnel, grant, limit, save);
        });
    }

    // ========== 私有辅助方法 ==========

    /**
     * 检查用户隧道权限是否已存在
     * 
     * @param userId 用户ID
     * @param tunnelId 隧道ID
     * @return 权限是否已存在
     */
    private boolean isUserTunnelPermissionExists(Integer userId, Integer tunnelId) {
        QueryWrapper<UserTunnel> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId).eq("tunnel_id", tunnelId);
        UserTunnel existingUserTunnel = this.getOne(queryWrapper);
        return existingUserTunnel != null;
    }

    /**
     * 构建用户隧道权限实体对象
     * 
     * @param userTunnelDto 用户隧道权限DTO
     * @return 构建完成的用户隧道权限对象
     */
    private UserTunnel buildUserTunnelEntity(UserTunnelDto userTunnelDto) {
        UserTunnel userTunnel = new UserTunnel();
        BeanUtils.copyProperties(userTunnelDto, userTunnel);
        return userTunnel;
    }

    /**
     * 从数据库获取用户隧道权限详情
     * 
     * @param userId 用户ID
     * @return 用户隧道权限详情列表
     */
    private List<UserTunnelWithDetailDto> getUserTunnelDetailsFromDatabase(Integer userId) {
        return this.baseMapper.getUserTunnelWithDetails(userId);
    }

    private List<Forward> forwards(UserTunnel grant) {
        return forwardService.list(new QueryWrapper<Forward>().eq("user_id", grant.getUserId())
                .eq("tunnel_id", grant.getTunnelId()).orderByAsc("id"));
    }
}
