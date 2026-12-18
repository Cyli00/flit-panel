package com.admin.entity;

import java.io.Serializable;

import lombok.Data;
import lombok.EqualsAndHashCode;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;

/**
 * <p>
 * 
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class UserTunnel implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键ID
     */
    @TableId(value = "id", type = IdType.AUTO)
    private Integer id;

    private Integer userId;

    private Integer tunnelId;

    private Long flow;

    private Long inFlow;

    private Long outFlow;

    private Long flowResetTime;

    private Long expTime;

    private Integer speedId;

    private Integer num;

    private Integer status;

}
