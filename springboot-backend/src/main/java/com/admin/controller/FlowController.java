package com.admin.controller;

import com.admin.agent.AgentIdentity;
import com.admin.common.dto.FlowDto;
import com.admin.common.dto.GostConfigDto;
import com.admin.common.task.CheckGostConfigAsync;
import com.admin.service.FlowAccounting;
import com.admin.service.QuotaEnforcer;
import com.alibaba.fastjson2.JSON;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/flow")
@RequiredArgsConstructor
@Slf4j
public class FlowController {
    private final FlowAccounting accounting;
    private final QuotaEnforcer quotaEnforcer;
    private final CheckGostConfigAsync configs;

    @GetMapping("/test")
    public String health() {
        return "test";
    }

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
        configs.cleanNodeConfigs(Long.toString(identity.nodeId()), config);
        return ResponseEntity.ok("ok");
    }

    @PostMapping("/upload")
    public ResponseEntity<String> uploadFlowData(@RequestBody String rawData,
                                                 @RequestAttribute(AgentIdentity.ATTRIBUTE) AgentIdentity identity) {
        FlowDto report;
        try {
            report = FlowDto.decode(identity.decode(rawData), identity.legacy());
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if ("web_api".equals(report.getN())) {
            return ResponseEntity.ok("ok");
        }
        FlowAccounting.Result result;
        try {
            result = accounting.record(identity, report);
        } catch (ArithmeticException | DataIntegrityViolationException e) {
            log.warn("节点 {} 的流量计数越界或约束冲突，已回滚", identity.nodeId());
            return ResponseEntity.unprocessableContent().build();
        } catch (TransientDataAccessException e) {
            return ResponseEntity.status(503).build();
        }
        if (result.grant() != null) {
            quotaEnforcer.check(result.user(), result.grant());
        }
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
