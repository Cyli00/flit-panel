package com.admin.controller;

import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.service.PaddingPolicies;
import com.admin.service.PaddingScheme;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/padding")
public class PaddingController {
    private final PaddingPolicies policies;

    @RequireRole
    @PostMapping("/list")
    public R list() {
        return R.ok(policies.list());
    }

    @RequireRole
    @PostMapping("/validate")
    public R validate(@RequestBody PaddingPolicies.Input input) {
        return R.ok(PaddingScheme.parse(input.text()));
    }

    @RequireRole
    @PostMapping("/save")
    public R save(@RequestBody PaddingPolicies.Input input) {
        policies.save(input);
        policies.dispatch();
        return list();
    }

    @RequireRole
    @PostMapping("/rotate")
    public R rotate(@RequestBody PaddingPolicies.Revision revision) {
        policies.rotate(revision);
        policies.dispatch();
        return list();
    }

    @RequireRole
    @PostMapping("/delete")
    public R delete(@RequestBody PaddingPolicies.Revision revision) {
        policies.delete(revision);
        return list();
    }
}
