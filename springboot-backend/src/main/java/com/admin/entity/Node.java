package com.admin.entity;

import java.io.Serializable;
import lombok.Data;
import lombok.EqualsAndHashCode;
import com.baomidou.mybatisplus.annotation.TableField;

/**
 * <p>
 * 
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class Node extends BaseEntity {

    private static final long serialVersionUID = 1L;

    private String name;

    private String secret;

    @TableField(exist = false)
    private String management;

    @TableField(exist = false)
    private boolean inUse;

    @TableField(exist = false)
    private boolean ptls;

    @TableField(exist = false)
    private boolean ptlsPool;

    public String managementState() {
        if (secret.startsWith("mtls:")) return "mtls";
        if (secret.startsWith("unbound:")) return "unbound";
        if (secret.startsWith("revoked:")) return "revoked";
        return "legacy";
    }

    public boolean requiresRevocation() {
        return switch (managementState()) {
            case "unbound", "revoked" -> false;
            default -> true;
        };
    }

    private String ip;

    private String serverIp;

    private String version;

    private Integer portSta;

    private Integer portEnd;

    private String portRange;

    private Integer http;

    private Integer tls;

    private Integer socks;

    @TableField(exist = false)
    private MonthlyTraffic monthlyTraffic;

    public record MonthlyTraffic(int resetDay, long nextReset, long uploaded, long downloaded) {}

}
