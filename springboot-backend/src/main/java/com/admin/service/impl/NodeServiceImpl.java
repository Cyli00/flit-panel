package com.admin.service.impl;

import com.admin.agent.AgentEnrollment;
import com.admin.common.dto.NodeDto;
import com.admin.common.dto.NodeUpdateDto;
import com.admin.common.lang.R;
import com.admin.common.exception.RequestRejectedException;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.ViteConfig;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import com.admin.service.NodeService;
import com.admin.service.ViteConfigService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.beans.BeanUtils;
import org.springframework.transaction.support.TransactionTemplate;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Objects;


/**
 * <p>
 * 节点服务实现类
 * 提供节点的增删改查功能，包括节点创建、更新、删除和查询操作
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Service
public class NodeServiceImpl extends ServiceImpl<NodeMapper, Node> implements NodeService {

    // ========== 常量定义 ==========
    
    /** 节点默认状态：启用 */
    private static final int NODE_STATUS_ACTIVE = 0;
    
    /** 成功响应消息 */
    private static final String SUCCESS_CREATE_MSG = "节点创建成功";
    private static final String SUCCESS_UPDATE_MSG = "节点更新成功";
    private static final String SUCCESS_DELETE_MSG = "节点删除成功";
    
    /** 错误响应消息 */
    private static final String ERROR_CREATE_MSG = "节点创建失败";
    private static final String ERROR_NODE_NOT_FOUND = "节点不存在";
    
    /** 端口范围验证相关消息 */
    private static final String ERROR_PORT_STA_REQUIRED = "起始端口不能为空";
    private static final String ERROR_PORT_END_REQUIRED = "结束端口不能为空";
    private static final String ERROR_PORT_RANGE_INVALID = "端口必须在1-65535范围内";
    private static final String ERROR_PORT_ORDER_INVALID = "结束端口不能小于起始端口";

    // ========== 依赖注入 ==========
    
    @Resource
    private TunnelMapper tunnelMapper;

    @Resource
    private com.admin.service.RelayPaths paths;

    @Resource
    private TransactionTemplate transactions;

    @Resource
    private WebSocketServer connections;

    @Resource
    private com.admin.service.NodeTraffic traffic;

    @Resource
    ViteConfigService viteConfigService;

    @Resource
    AgentEnrollment enrollment;

    @Value("${flit.release:dev}")
    private String release;

    @Value("${flit.install.sha256:}")
    private String installSha256;

    @Value("${flit.install.base.url:}")
    private String installBaseUrl;

    // ========== 公共接口实现 ==========

    /**
     * 创建新节点
     * 
     * @param nodeDto 节点创建数据传输对象
     * @return 创建结果响应
     */
    @Override
    @org.springframework.transaction.annotation.Transactional
    public R createNode(NodeDto nodeDto) {
        Node node = buildNewNode(nodeDto);
        boolean result = this.save(node);
        if (!result) return R.err(ERROR_CREATE_MSG);
        traffic.configure(node.getId(), nodeDto.getTrafficResetDay());
        return R.ok(SUCCESS_CREATE_MSG);
    }



    /**
     * 获取所有节点列表
     * 注意：返回结果中会隐藏节点密钥信息
     * 
     * @return 包含所有节点的响应对象
     */
    @Override
    public R getAllNodes() {
        List<Node> nodeList = this.list();
        hideNodeSecrets(nodeList);
        traffic.attach(nodeList);
        return R.ok(nodeList);
    }

    /**
     * 更新节点信息
     * 
     * @param nodeUpdateDto 节点更新数据传输对象
     * @return 更新结果响应
     */
    @Override
    public R updateNode(NodeUpdateDto nodeUpdateDto) {
        // 1. 验证节点是否存在
        Node node = this.getById(nodeUpdateDto.getId());
        if (node == null) {
            return R.err(ERROR_NODE_NOT_FOUND);
        }

        Long revision = nodeUpdateDto.getUpdatedTime();
        if (revision != null && !Objects.equals(revision, node.getUpdatedTime()))
            return R.err("节点已被修改，请刷新后重试");
        Node updateNode = buildUpdateNode(nodeUpdateDto, node);
        var saved = transactions.execute(status -> {
            var match = new UpdateWrapper<Node>().eq("id", node.getId());
            if (node.getUpdatedTime() == null) match.isNull("updated_time");
            else match.eq("updated_time", node.getUpdatedTime());
            if (!this.update(updateNode, match)) return false;
            traffic.configure(node.getId(), nodeUpdateDto.getTrafficResetDay());
            tunnelMapper.update(null, new UpdateWrapper<Tunnel>().eq("in_node_id", updateNode.getId())
                    .set("in_ip", updateNode.getIp()));
            tunnelMapper.update(null, new UpdateWrapper<Tunnel>().eq("out_node_id", updateNode.getId())
                    .set("out_ip", updateNode.getServerIp()));
            return true;
        });
        if (!Boolean.TRUE.equals(saved)) return R.err("节点已变更，请刷新后重试");
        boolean inboundChanged = (updateNode.getHttp() != null && !Objects.equals(node.getHttp(), updateNode.getHttp()))
                || (updateNode.getTls() != null && !Objects.equals(node.getTls(), updateNode.getTls()))
                || (updateNode.getSocks() != null && !Objects.equals(node.getSocks(), updateNode.getSocks()));
        if (inboundChanged && node.requiresRevocation() && !connections.syncInbound(node.getId()))
            return R.ok("配置已保存，等待节点确认入站策略");
        return R.ok(SUCCESS_UPDATE_MSG);
    }

    /**
     * 删除节点
     * 删除前会检查是否有隧道正在使用该节点
     * 
     * @param id 节点ID
     * @return 删除结果响应
     */
    @Override
    public R deleteNode(Long id) {
        if (id == null || id < 1) return R.err("节点 ID 无效");
        Node node = getById(id);
        if (node == null) return R.err(ERROR_NODE_NOT_FOUND);
        if (node.requiresRevocation()) return R.err("请先吊销节点接入凭据，再删除节点");
        if (paths.referencedNodes().contains(id)) return R.err("请先移除引用此节点的隧道");
        try {
            if (!enrollment.deleteInactive(node)) return R.err("节点接入状态已变化，请刷新重试");
        } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            return R.err("节点仍被引用，请刷新后重试");
        }
        connections.nodeDeleted(id);
        return R.ok(SUCCESS_DELETE_MSG);
    }

    /**
     * 根据ID获取节点信息
     * 
     * @param id 节点ID
     * @return 节点对象
     * @throws RuntimeException 当节点不存在时抛出异常
     */
    @Override
    public Node getNodeById(Long id) {
        Node node = this.getById(id);
        if (node == null) {
            throw new RequestRejectedException(ERROR_NODE_NOT_FOUND);
        }
        return node;
    }

    // ========== 私有辅助方法 ==========

    /**
     * 构建新节点对象
     * 
     * @param nodeDto 节点创建DTO
     * @return 构建完成的节点对象
     */
    private Node buildNewNode(NodeDto nodeDto) {
        Node node = new Node();
        BeanUtils.copyProperties(nodeDto, node);
        
        // 验证端口范围
        validatePortRange(node.getPortSta(), node.getPortEnd());
        com.admin.service.RelayPaths.normalize(node);
        
        // 设置默认属性
        node.setSecret("unbound:" + java.util.UUID.randomUUID().toString().replace("-", ""));
        node.setStatus(NODE_STATUS_ACTIVE);
        
        // 设置时间戳
        long currentTime = System.currentTimeMillis();
        node.setCreatedTime(currentTime);
        node.setUpdatedTime(currentTime);
        
        return node;
    }

    /**
     * 构建节点更新对象
     * 
     * @param nodeUpdateDto 节点更新DTO
     * @return 构建完成的更新对象
     */
    private Node buildUpdateNode(NodeUpdateDto nodeUpdateDto, Node prior) {
        Node node = new Node();
        node.setId(nodeUpdateDto.getId());
        node.setName(nodeUpdateDto.getName());
        node.setIp(nodeUpdateDto.getIp());
        node.setServerIp(nodeUpdateDto.getServerIp());
        node.setPortSta(nodeUpdateDto.getPortSta());
        node.setPortEnd(nodeUpdateDto.getPortEnd());
        node.setPortRange(nodeUpdateDto.getPortRange());
        if (node.getPortRange() == null) {
            if (Objects.equals(prior.getPortSta(), node.getPortSta())
                    && Objects.equals(prior.getPortEnd(), node.getPortEnd())) node.setPortRange(prior.getPortRange());
        }
        node.setHttp(nodeUpdateDto.getHttp());
        node.setTls(nodeUpdateDto.getTls());
        node.setSocks(nodeUpdateDto.getSocks());
        // 验证端口范围
        validatePortRange(node.getPortSta(), node.getPortEnd());
        com.admin.service.RelayPaths.normalize(node);
        
        node.setUpdatedTime(Math.max(System.currentTimeMillis(), prior.getUpdatedTime() == null ? 1 : prior.getUpdatedTime() + 1));
        return node;
    }

    /**
     * 隐藏节点列表中的密钥信息
     * 
     * @param nodeList 节点列表
     */
    private void hideNodeSecrets(List<Node> nodeList) {
        var inUse = paths.referencedNodes();
        for (Node node : nodeList) {
            node.setManagement(node.managementState());
            node.setPtls(WebSocketServer.supportsPadding(node.getId()));
            node.setPtlsPool(WebSocketServer.supportsPadding(node.getId(), true));
            node.setInUse(inUse.contains(node.getId()));
            node.setSecret(null);
        }
    }

    /**
     * 获取节点安装命令
     * 根据节点信息生成对应的安装命令
     * 
     * @param id 节点ID
     * @return 包含安装命令的响应对象
     */
    @Override
    public R getInstallCommand(Long id) {
        // 1. 验证节点是否存在
        Node node = this.getById(id);
        if (node == null) {
            return R.err(ERROR_NODE_NOT_FOUND);
        }

        // 2. 构建安装命令
        return buildInstallCommand(node);
    }

    @lombok.Getter
    private static final class InstallCommand extends R {
        private final String caFingerprint;
        private final boolean localScript;

        private InstallCommand(String command, String caFingerprint, boolean localScript) {
            setData(command);
            this.caFingerprint = caFingerprint;
            this.localScript = localScript;
        }
    }

    private R buildInstallCommand(Node node) {
        ViteConfig viteConfig = viteConfigService.getOne(new QueryWrapper<ViteConfig>().eq("name", "ip"));
        if (viteConfig == null) return R.err("请先前往网站配置中设置ip");

        try {
            if (!release.matches("dev|v[0-9]+[.][0-9]+[.][0-9]+")) {
                return R.err("面板发布版本无效");
            }
            String source = installBaseUrl;
            if (!source.isEmpty()) {
                if (source.length() > 256 || !source.matches("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*"))
                    return R.err("安装包地址必须是有效的 HTTPS 目录");
                var uri = java.net.URI.create(source);
                if (uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535)
                    return R.err("安装包地址的主机名或端口无效");
            } else if (!"dev".equals(release)) {
                source = "https://github.com/Cyli00/flit-panel/releases/download/" + release;
            }
            boolean local = source.isEmpty();
            if (!local && !installSha256.matches("[a-f0-9]{64}")) {
                return R.err("缺少本版本的安装脚本摘要，请检查部署配置");
            }
            var grant = enrollment.invite(node, viteConfig.getValue().trim());
            String command = "printf '%s' '" + grant.bundle() + "' | FLIT_CA_SHA256=" + grant.fingerprint()
                    + " bash ./install.sh --enroll";
            if (!local) {
                command = "(set -eu; umask 077; work=$(mktemp -d /tmp/flit-install.XXXXXXXX); "
                        + "trap 'rm -f -- \"$work/install.sh\"; rmdir -- \"$work\"' EXIT; cd \"$work\"; "
                        + "curl -fsSL --proto '=https' --proto-redir '=https' --connect-timeout 10 --max-time 45 --max-filesize 1048576 --retry 2 --retry-max-time 90 "
                        + "'" + source + "/install.sh' -o install.sh || { rc=$?; if [ \"$rc\" -eq 60 ]; then "
                        + "echo '安装脚本证书校验失败，请检查节点系统时间、CA 和下载地址' >&2; fi; exit \"$rc\"; }; "
                        + "echo '" + installSha256 + "  install.sh' | sha256sum -c -; " + command + ")";
            }
            return new InstallCommand(command, grant.fingerprint(), local);
        } catch (RequestRejectedException e) {
            return R.err(e.getMessage());
        } catch (IllegalArgumentException e) {
            return R.err("请将节点接入地址配置为主机名或 IP 加端口，IPv6 请加方括号");
        } catch (Exception e) {
            throw new IllegalStateException("生成节点安装凭据失败", e);
        }
    }

    /**
     * 验证端口范围的有效性
     * 
     * @param portSta 起始端口
     * @param portEnd 结束端口
     * @throws RuntimeException 当端口范围无效时抛出异常
     */
    private void validatePortRange(Integer portSta, Integer portEnd) {
        // 检查起始端口是否为空
        if (portSta == null) {
            throw new RequestRejectedException(ERROR_PORT_STA_REQUIRED);
        }
        
        // 检查结束端口是否为空
        if (portEnd == null) {
            throw new RequestRejectedException(ERROR_PORT_END_REQUIRED);
        }
        
        // 检查端口范围是否在有效区间内
        if (portSta < 1 || portSta > 65535 || portEnd < 1 || portEnd > 65535) {
            throw new RequestRejectedException(ERROR_PORT_RANGE_INVALID);
        }
        
        // 检查端口顺序是否正确
        if (portEnd < portSta) {
            throw new RequestRejectedException(ERROR_PORT_ORDER_INVALID);
        }
    }

}
