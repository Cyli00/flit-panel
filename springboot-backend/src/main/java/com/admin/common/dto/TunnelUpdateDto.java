package com.admin.common.dto;

import lombok.Data;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import java.math.BigDecimal;

@Data
public class TunnelUpdateDto {
    
    @NotNull(message = "隧道ID不能为空")
    private Long id;
    
    @NotBlank(message = "隧道名称不能为空")
    private String name;
    
    @NotNull(message = "流量计算类型不能为空")
    private Integer flow;
    
    // 流量倍率
    @DecimalMin(value = "0.0", inclusive = false, message = "流量倍率必须大于0.0")
    @DecimalMax(value = "100.0", message = "流量倍率不能大于100.0")
    private BigDecimal trafficRatio;

    @NotBlank
    private String protocol;

    private java.util.List<com.admin.service.RelayPaths.Hop> hops;

    // TCP监听地址
    @NotBlank
    private String tcpListenAddr;
    
    // UDP监听地址
    @NotBlank
    private String udpListenAddr;

    private String interfaceName;
}
