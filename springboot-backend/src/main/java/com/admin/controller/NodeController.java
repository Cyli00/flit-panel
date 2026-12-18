package com.admin.controller;


import com.admin.common.annotation.RequireRole;
import com.admin.common.aop.LogAnnotation;
import com.admin.common.dto.NodeDto;
import com.admin.common.dto.NodeUpdateDto;
import com.admin.common.lang.R;
import com.admin.common.utils.AdminSocketTickets;
import com.admin.agent.AgentEnrollment;
import com.admin.common.utils.WebSocketServer;
import javax.annotation.Resource;
import javax.servlet.http.HttpServletResponse;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@RestController
@CrossOrigin
@RequestMapping("/api/v1/node")
public class NodeController extends BaseController {

    @Resource
    private AdminSocketTickets tickets;

    @RequireRole
    @PostMapping("/monitor-ticket")
    public R monitorTicket(@RequestHeader("Authorization") String token,
                           @RequestHeader(value = "Origin", required = false) String origin,
                           HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        String ticket = tickets.issue(token, origin);
        return ticket == null ? R.err(429, "监控连接繁忙，请稍后重试") : R.ok(ticket);
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/create")
    public R create(@Validated @RequestBody NodeDto nodeDto) {
        return nodeService.createNode(nodeDto);
    }


    @LogAnnotation
    @RequireRole
    @PostMapping("/list")
    public R list() {
        return nodeService.getAllNodes();
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/update")
    public R update(@Validated @RequestBody NodeUpdateDto nodeUpdateDto) {
        return nodeService.updateNode(nodeUpdateDto);
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/delete")
    public R delete(@RequestBody Map<String, Object> params) {
        Long id = Long.valueOf(params.get("id").toString());
        return nodeService.deleteNode(id);
    }

    @Resource
    private AgentEnrollment enrollment;

    @RequireRole
    @PostMapping("/revoke")
    public R revoke(@RequestBody Map<String, Long> params) {
        Long id = params.get("id");
        if (id == null || id < 1 || !enrollment.revoke(id)) {
            return R.err("节点不存在");
        }
        WebSocketServer.disconnectNode(id);
        return R.ok();
    }

    @LogAnnotation
    @RequireRole
    @PostMapping("/install")
    public R getInstallCommand(@RequestBody Map<String, Long> params, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        Long id = params.get("id");
        if (id == null || id < 1) return R.err("节点 ID 无效");
        return nodeService.getInstallCommand(id);
    }

}
