import { parsePorts } from "@/utils/ports";
import { useState, useEffect, useRef } from "react";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Button } from "@heroui/button";
import { Input } from "@heroui/input";
import { Textarea } from "@heroui/input";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Chip } from "@heroui/chip";
import { Select, SelectItem } from "@heroui/select";
import { Switch } from "@heroui/switch";
import { Spinner } from "@heroui/spinner";
import { Alert } from "@heroui/alert";
import { Divider } from "@heroui/divider";
import { DeleteIcon, EditIcon } from "@/components/icons";
import { Progress } from "@heroui/progress";
import toast from 'react-hot-toast';
import { panelBase } from '@/api/network';


import { 
  createNode, 
  getNodeList, 
  getMonitorTicket,
  updateNode, 
  deleteNode,
  revokeNodeIdentity,
  getNodeInstallCommand
} from "@/api";

interface MonthlyTraffic {
  uploaded: number;
  downloaded: number;
  resetDay: number;
  nextReset: number;
}

interface ClockSample {
  offsetMs: number;
  rttMs: number;
}

function ClockOffset({ sample }: { sample?: ClockSample }) {
  if (!sample || !Number.isSafeInteger(sample.offsetMs) || !Number.isSafeInteger(sample.rttMs)
      || sample.rttMs < 0 || sample.rttMs > 2000) {
    return <span className="text-xs text-default-400">未测量</span>;
  }

  const magnitude = Math.abs(sample.offsetMs);
  const minimum = magnitude - Math.ceil(sample.rttMs / 2);
  const warning = minimum >= 5000;
  const color = minimum >= 60000 ? "danger" : "warning";
  const duration = magnitude < 1000 ? `${magnitude} ms`
    : magnitude < 60_000 ? `${(magnitude / 1000).toFixed(1)} 秒`
    : magnitude < 3_600_000 ? `${Math.floor(magnitude / 60_000)}分${Math.floor(magnitude / 1000) % 60}秒`
    : magnitude < 86_400_000 ? `${(magnitude / 3_600_000).toFixed(1)} 小时`
    : `${Math.floor(magnitude / 86_400_000)} 天`;
  const text = minimum <= 0 ? "接近一致" : `${sample.offsetMs > 0 ? "快" : "慢"} ${duration}`;
  const detail = `相对面板估算，往返 ${sample.rttMs} ms${warning ? "，请检查节点和面板的时间同步服务" : ""}`;

  return warning ? (
    <Chip color={color} variant="flat" size="sm" title={detail}>偏差过大 · {text}</Chip>
  ) : (
    <span className="text-xs tabular-nums" title={detail}>{text}</span>
  );
}

interface Node {
  monthlyTraffic?: MonthlyTraffic;
  portRange?: string;
  id: number;
  name: string;
  ip: string;
  serverIp: string;
  portSta: number;
  portEnd: number;
  version?: string;
  updatedTime?: number;
  inUse: boolean;
  management: 'mtls' | 'legacy' | 'unbound' | 'revoked';
  http?: number;
  tls?: number;
  socks?: number;
  status: number; // 1: 在线, 0: 离线
  connectionStatus: 'online' | 'offline';
  systemInfo?: {
    clock?: ClockSample;
    cpuUsage: number;
    memoryUsage: number;
    uploadTraffic: number;
    downloadTraffic: number;
    uploadSpeed: number;
    downloadSpeed: number;
    uptime: number;
  } | null;
  copyLoading?: boolean;
}

interface NodeForm {
  trafficResetDay: number;
  updatedTime?: number;
  portRange?: string;
  id: number | null;
  name: string;
  ipString: string;
  serverIp: string;
  portSta: number;
  portEnd: number;
  http: number;
  tls: number;
  socks: number;
}

const hasIdentity = (node: Node) => node.management === 'mtls' || node.management === 'legacy';
const installLabel = { unbound: '安装', revoked: '重新接入', mtls: '重新接入', legacy: '安全迁移' };

function NodeStatus({ node }: { node: Node }) {
  const online = node.connectionStatus === 'online';
  const state = node.management === 'revoked' ? '已吊销'
    : node.management === 'unbound' ? '待接入' : online ? '在线' : '离线';
  return (
    <Chip size="sm" variant="flat" color={hasIdentity(node) ? (online ? 'success' : 'danger') : 'default'}>
      {state}
    </Chip>
  );
}

export default function NodePage() {
  const [nodeList, setNodeList] = useState<Node[]>([]);
  const [loading, setLoading] = useState(false);
  const [dialogVisible, setDialogVisible] = useState(false);
  const [dialogTitle, setDialogTitle] = useState('');
  const [isEdit, setIsEdit] = useState(false);
  const [submitLoading, setSubmitLoading] = useState(false);
  const [action, setAction] = useState<{ kind: 'delete' | 'revoke'; node: Node } | null>(null);
  const [processing, setProcessing] = useState(false);
  const revoking = action?.kind === 'revoke';
  const blocked = action?.kind === 'delete' && action.node.inUse;
  const [form, setForm] = useState<NodeForm>({
    id: null,
    trafficResetDay: 1,
    name: '',
    ipString: '',
    serverIp: '',
    portSta: 1000,
    portEnd: 65535,
    http: 0,
    tls: 0,
    socks: 0
  });
  const [errors, setErrors] = useState<Record<string, string>>({});
  
  // 安装命令相关状态
  const [installation, setInstallation] = useState<{
    id: number;
    name: string;
    command: string;
    fingerprint: string;
    local: boolean;
    enrolled?: boolean;
  } | null>(null);

  const websocketRef = useRef<WebSocket | null>(null);
  const socketGeneration = useRef(0);
  const reconnectTimerRef = useRef<NodeJS.Timeout | null>(null);
  const reconnectAttemptsRef = useRef(0);
  const maxReconnectAttempts = 5;
  const [monitor, setMonitor] = useState<"connected" | "retrying" | "disconnected">("connected");
  const listRequest = useRef(0);
  const updates = useRef<Map<string, any> | null>(null);

  useEffect(() => {
    loadNodes();
    initWebSocket();
    
    return () => {
      listRequest.current++;
      closeWebSocket();
    };
  }, []);

  const nextReset = nodeList.reduce((earliest, node) => {
    const totals = node.monthlyTraffic;
    if (!totals || (!totals.uploaded && !totals.downloaded)) return earliest;
    return Math.min(earliest, totals.nextReset);
  }, Infinity);

  useEffect(() => {
    if (!Number.isFinite(nextReset)) return;
    let timer: number;
    const reset = () => {
      const now = Date.now();
      if (now < nextReset) {
        timer = window.setTimeout(reset, Math.min(nextReset - now, 2_147_483_647));
        return;
      }
      setNodeList(nodes => nodes.map(node => {
        const totals = node.monthlyTraffic;
        if (!totals || totals.nextReset > now) return node;
        return { ...node, monthlyTraffic: { ...totals, uploaded: 0, downloaded: 0 } };
      }));
    };
    reset();
    return () => window.clearTimeout(timer);
  }, [nextReset]);

  // 加载节点列表
  const loadNodes = async (silent = false) => {
    const request = ++listRequest.current;
    updates.current = new Map();
    if (!silent) setLoading(true);
    try {
      const res = await getNodeList();
      if (request !== listRequest.current) return;
      if (res.code === 0) {
        setNodeList(res.data.map((node: any) => ({
          ...node,
          connectionStatus: node.status === 1 ? 'online' : 'offline',
          systemInfo: null,
          copyLoading: false
        })));
        setInstallation(prev => {
          if (!prev) return null;
          const current = res.data.find((node: Node) => node.id === prev.id);
          return current && current.management !== "revoked" ? prev : null;
        });
        for (const event of updates.current.values()) handleWebSocketMessage(event);
      } else {
        toast.error(res.msg || '加载节点列表失败');
      }
    } catch (error) {
      toast.error('网络错误，请重试');
    } finally {
      if (request === listRequest.current) {
        updates.current = null;
        setLoading(false);
      }
    }
  };

  // 初始化WebSocket连接
  const initWebSocket = async () => {
    if (websocketRef.current && 
        (websocketRef.current.readyState === WebSocket.OPEN || 
         websocketRef.current.readyState === WebSocket.CONNECTING)) {
      return;
    }
    
    if (websocketRef.current) {
      closeWebSocket();
    }
    
    const generation = ++socketGeneration.current;
    try {
      const address = panelBase();
      if (!address) { attemptReconnect(); return; }
      const base = new URL(address);
      const wsUrl = new URL('../../system-info?type=0', base);
      wsUrl.protocol = base.protocol === 'https:' ? 'wss:' : 'ws:';
      const ticket = await getMonitorTicket();
      if (generation !== socketGeneration.current || address !== panelBase()) return;
      if (ticket.code !== 0 || !ticket.data) {
        if (ticket.code !== 401 && ticket.code !== 403) attemptReconnect();
        else setMonitor("disconnected");
        return;
      }
      websocketRef.current = new WebSocket(wsUrl, ['flit.monitor.v1', ticket.data]);
      
      websocketRef.current.onopen = () => {
        setMonitor("connected");
        reconnectAttemptsRef.current = 0;
        void loadNodes(true);
      };
      
      websocketRef.current.onmessage = (event) => {
        try {
          const data = JSON.parse(event.data);
          if (updates.current) {
            const key = data.id + ":" + data.type;
            updates.current.delete(key);
            updates.current.set(key, data);
          }
          handleWebSocketMessage(data);
        } catch (error) {
          // 解析失败时不输出错误信息
        }
      };
      
      websocketRef.current.onerror = () => {
        // WebSocket错误时不输出错误信息
      };
      
      websocketRef.current.onclose = (event) => {
        websocketRef.current = null;
        if (event.code !== 1008) attemptReconnect();
        else setMonitor("disconnected");
      };
    } catch (error) {
      if (generation === socketGeneration.current) attemptReconnect();
    }
  };

  // 处理WebSocket消息
  const handleWebSocketMessage = (data: any) => {
    const { id, type, data: messageData } = data;
    
    if (type === 'deleted' || type === 'management') {
      setInstallation(prev => {
        if (!prev || prev.id != id) return prev;
        if (type === "deleted" || messageData === "revoked") return null;
        return data.enrolled ? { ...prev, enrolled: true, command: "" } : prev;
      });
      setAction(prev => prev?.node.id == id ? null : prev);
      if (type === 'deleted') {
        setNodeList(prev => prev.filter(node => node.id != id));
        return;
      }
      setNodeList(prev => prev.map(node => {
        if (node.id != id) return node;
        if (messageData === 'revoked') {
          return { ...node, management: 'revoked', status: 0, connectionStatus: 'offline', systemInfo: null };
        }
        return { ...node, management: messageData, version: data.version ?? node.version };
      }));
    } else if (type === 'status') {
      setNodeList(prev => prev.map(node => {
        if (node.id == id) {
          return {
            ...node,
            status: messageData,
            connectionStatus: messageData === 1 ? 'online' : 'offline',
            systemInfo: null
          };
        }
        return node;
      }));
    } else if (type === 'info') {
      setNodeList(prev => prev.map(node => {
        if (node.id == id) {
          try {
            let systemInfo;
            if (typeof messageData === 'string') {
              systemInfo = JSON.parse(messageData);
            } else {
              systemInfo = messageData;
            }
            
            const currentUpload = parseInt(systemInfo.bytes_transmitted) || 0;
            const currentDownload = parseInt(systemInfo.bytes_received) || 0;
            const currentUptime = parseInt(systemInfo.uptime) || 0;
            
            let uploadSpeed = 0;
            let downloadSpeed = 0;
            
            if (node.systemInfo && node.systemInfo.uptime) {
              const timeDiff = currentUptime - node.systemInfo.uptime;
              
              if (timeDiff > 0 && timeDiff <= 10) {
                const lastUpload = node.systemInfo.uploadTraffic || 0;
                const lastDownload = node.systemInfo.downloadTraffic || 0;
                
                const uploadDiff = currentUpload - lastUpload;
                const downloadDiff = currentDownload - lastDownload;
                
                const uploadReset = currentUpload < lastUpload;
                const downloadReset = currentDownload < lastDownload;
                
                if (!uploadReset && uploadDiff >= 0) {
                  uploadSpeed = uploadDiff / timeDiff;
                }
                
                if (!downloadReset && downloadDiff >= 0) {
                  downloadSpeed = downloadDiff / timeDiff;
                }
              }
            }
            
            return {
              ...node,
              status: 1,
              connectionStatus: 'online',
              monthlyTraffic: systemInfo.monthlyTraffic ?? node.monthlyTraffic,
              systemInfo: {
                clock: systemInfo.clock,
                cpuUsage: parseFloat(systemInfo.cpu_usage) || 0,
                memoryUsage: parseFloat(systemInfo.memory_usage) || 0,
                uploadTraffic: currentUpload,
                downloadTraffic: currentDownload,
                uploadSpeed: uploadSpeed,
                downloadSpeed: downloadSpeed,
                uptime: currentUptime
              }
            };
          } catch (error) {
            return node;
          }
        }
        return node;
      }));
    }
  };

  // 尝试重新连接
  const attemptReconnect = () => {
    if (reconnectAttemptsRef.current < maxReconnectAttempts) {
      setMonitor("retrying");
      reconnectAttemptsRef.current++;
      
      reconnectTimerRef.current = setTimeout(() => {
        initWebSocket();
      }, 3000 * reconnectAttemptsRef.current);
    } else setMonitor("disconnected");
  };

  // 关闭WebSocket连接
  const closeWebSocket = () => {
    socketGeneration.current++;
    if (reconnectTimerRef.current) {
      clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = null;
    }
    
    reconnectAttemptsRef.current = 0;
    
    if (websocketRef.current) {
      websocketRef.current.onopen = null;
      websocketRef.current.onmessage = null;
      websocketRef.current.onerror = null;
      websocketRef.current.onclose = null;
      
      if (websocketRef.current.readyState === WebSocket.OPEN || 
          websocketRef.current.readyState === WebSocket.CONNECTING) {
        websocketRef.current.close();
      }
      
      websocketRef.current = null;
    }
    
    setNodeList(prev => prev.map(node => ({
      ...node,
      connectionStatus: 'offline',
      systemInfo: null
    })));
  };


  
  // 格式化速度
  const formatSpeed = (bytesPerSecond: number): string => {
    if (bytesPerSecond === 0) return '0 B/s';
    
    const k = 1024;
    const sizes = ['B/s', 'KB/s', 'MB/s', 'GB/s', 'TB/s'];
    const i = Math.floor(Math.log(bytesPerSecond) / Math.log(k));
    
    return parseFloat((bytesPerSecond / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
  };

  // 格式化开机时间
  const formatUptime = (seconds: number): string => {
    if (seconds === 0) return '-';
    
    const days = Math.floor(seconds / 86400);
    const hours = Math.floor((seconds % 86400) / 3600);
    const minutes = Math.floor((seconds % 3600) / 60);
    
    if (days > 0) {
      return `${days}天${hours}小时`;
    } else if (hours > 0) {
      return `${hours}小时${minutes}分钟`;
    } else {
      return `${minutes}分钟`;
    }
  };

  // 格式化流量
  const formatTraffic = (bytes: number): string => {
    if (bytes === 0) return '0 B';
    
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', 'TB', 'PB', 'EB'];
    const i = Math.min(sizes.length - 1, Math.floor(Math.log(bytes) / Math.log(k)));
    
    return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
  };

  // 获取进度条颜色
  const getProgressColor = (value: number, offline = false): "default" | "primary" | "secondary" | "success" | "warning" | "danger" => {
    if (offline) return "default";
    if (value <= 50) return "success";
    if (value <= 80) return "warning";
    return "danger";
  };

  // 验证IP地址格式
  const validateIp = (ip: string): boolean => {
    if (!ip || !ip.trim()) return false;
    
    const trimmedIp = ip.trim();
    
    // IPv4格式验证
    const ipv4Regex = /^(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$/;
    
    // IPv6格式验证
    const ipv6Regex = /^(([0-9a-fA-F]{1,4}:){7,7}[0-9a-fA-F]{1,4}|([0-9a-fA-F]{1,4}:){1,7}:|([0-9a-fA-F]{1,4}:){1,6}:[0-9a-fA-F]{1,4}|([0-9a-fA-F]{1,4}:){1,5}(:[0-9a-fA-F]{1,4}){1,2}|([0-9a-fA-F]{1,4}:){1,4}(:[0-9a-fA-F]{1,4}){1,3}|([0-9a-fA-F]{1,4}:){1,3}(:[0-9a-fA-F]{1,4}){1,4}|([0-9a-fA-F]{1,4}:){1,2}(:[0-9a-fA-F]{1,4}){1,5}|[0-9a-fA-F]{1,4}:((:[0-9a-fA-F]{1,4}){1,6})|:((:[0-9a-fA-F]{1,4}){1,7}|:)|fe80:(:[0-9a-fA-F]{0,4}){0,4}%[0-9a-zA-Z]{1,}|::(ffff(:0{1,4}){0,1}:){0,1}((25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])\.){3,3}(25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])|([0-9a-fA-F]{1,4}:){1,4}:((25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9])\.){3,3}(25[0-5]|(2[0-4]|1{0,1}[0-9]){0,1}[0-9]))$/;
    
    if (ipv4Regex.test(trimmedIp) || ipv6Regex.test(trimmedIp) || trimmedIp === 'localhost') {
      return true;
    }
    
    // 验证域名格式
    if (/^\d+$/.test(trimmedIp)) return false;
    
    const domainRegex = /^[a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?)+$/;
    const singleLabelDomain = /^[a-zA-Z][a-zA-Z0-9\-]{0,62}$/;
    
    return domainRegex.test(trimmedIp) || singleLabelDomain.test(trimmedIp);
  };

  // 表单验证
  const validateForm = (): boolean => {
    const newErrors: Record<string, string> = {};
    
    if (!form.name.trim()) {
      newErrors.name = '请输入节点名称';
    } else if (form.name.trim().length < 2) {
      newErrors.name = '节点名称长度至少2位';
    } else if (form.name.trim().length > 50) {
      newErrors.name = '节点名称长度不能超过50位';
    }
    
    if (!form.ipString.trim()) {
      newErrors.ipString = '请输入入口IP地址';
    } else {
      const ips = form.ipString.split('\n').map(ip => ip.trim()).filter(ip => ip);
      if (ips.length === 0) {
        newErrors.ipString = '请输入至少一个有效IP地址';
      } else {
        for (let i = 0; i < ips.length; i++) {
          if (!validateIp(ips[i])) {
            newErrors.ipString = `第${i + 1}行IP地址格式错误: ${ips[i]}`;
            break;
          }
        }
      }
    }
    
    if (!form.serverIp.trim()) {
      newErrors.serverIp = '请输入服务器IP地址';
    } else if (!validateIp(form.serverIp.trim())) {
      newErrors.serverIp = '请输入有效的IPv4、IPv6地址或域名';
    }
    
    if (form.portRange?.trim()) {
      if (!parsePorts(form.portRange)) newErrors.portRange = "请填写 1–65535 内不重叠的端口，如 1000-2000,8443";
    } else if (form.portSta < 1 || form.portSta > 65535) {
      newErrors.portSta = '端口范围必须在1-65535之间';
    } else if (form.portEnd < form.portSta || form.portEnd > 65535) {
      newErrors.portEnd = '结束端口应介于起始端口与 65535 之间';
    }

    setErrors(newErrors);
    return Object.keys(newErrors).length === 0;
  };

  // 新增节点
  const handleAdd = () => {
    setDialogTitle('新增节点');
    setIsEdit(false);
    setDialogVisible(true);
    resetForm();
  };

  // 编辑节点
  const handleEdit = (node: Node) => {
    setDialogTitle('编辑节点');
    setIsEdit(true);
    setForm({
      id: node.id,
      updatedTime: node.updatedTime,
      trafficResetDay: node.monthlyTraffic?.resetDay ?? 1,
      name: node.name,
      ipString: node.ip ? node.ip.split(',').map(ip => ip.trim()).join('\n') : '',
      serverIp: node.serverIp || '',
      portSta: node.portSta,
      portEnd: node.portEnd,
      portRange: node.portRange === `${node.portSta}-${node.portEnd}` ? "" : node.portRange ?? "",
      http: node.http ?? 0,
      tls: node.tls ?? 0,
      socks: node.socks ?? 0
    });
    setDialogVisible(true);
  };

  const confirmAction = async () => {
    if (!action || processing || blocked) return;
    setProcessing(true);
    try {
      const request = revoking ? revokeNodeIdentity : deleteNode;
      const result = await request(action.node.id);
      if (result.code === 0) {
        toast.success(revoking ? '已吊销接入凭据，节点配置已保留' : '节点已删除');
      } else {
        toast.error(result.msg || '操作失败，请刷新后重试');
      }
      setAction(null);
      await loadNodes();
    } finally {
      setProcessing(false);
    }
  };

  // 复制安装命令
  const handleCopyInstallCommand = async (node: Node) => {
    setNodeList(prev => prev.map(n => 
      n.id === node.id ? { ...n, copyLoading: true } : n
    ));
    
    try {
      const res = await getNodeInstallCommand(node.id);
      if (res.code === 0 && res.data && 'caFingerprint' in res && typeof res.caFingerprint === 'string' &&
          /^[0-9a-f]{64}$/.test(res.caFingerprint) && 'localScript' in res && typeof res.localScript === 'boolean') {
        setInstallation({
          id: node.id,
          name: node.name,
          command: res.data,
          fingerprint: res.caFingerprint,
          local: res.localScript
        });
      } else {
        toast.error(res.msg || '获取安装命令失败');
      }
    } catch (error) {
      toast.error('获取安装命令失败');
    } finally {
      setNodeList(prev => prev.map(n => 
        n.id === node.id ? { ...n, copyLoading: false } : n
      ));
    }
  };

  const closeInstall = () => {
    setInstallation(null);
  };

  const handleManualCopy = async () => {
    if (!installation) return;
    try {
      await navigator.clipboard.writeText(installation.command);
      toast.success('安装命令已复制到剪贴板');
    } catch (error) {
      toast.error('复制失败，请手动选择文本复制');
    }
  };

  // 提交表单
  const handleSubmit = async () => {
    if (submitLoading || !validateForm()) return;
    
    setSubmitLoading(true);
    
    try {
      const { id, updatedTime, ipString, ...settings } = form;
      const ip = ipString
        .split('\n')
        .map(ip => ip.trim())
        .filter(ip => ip)
        .join(',');
        
      const custom = parsePorts(settings.portRange ?? "");
      const data = { ...settings, ip, portRange: custom?.portRange ?? "",
        portSta: custom?.portSta ?? settings.portSta, portEnd: custom?.portEnd ?? settings.portEnd };
      const res = isEdit
        ? await updateNode({ ...data, id, updatedTime })
        : await createNode(data);
      if (res.code === 0) {
        toast.success(typeof res.data === 'string' ? res.data : '已保存');
        setDialogVisible(false);
        await loadNodes();
      } else {
        toast.error(res.msg || (isEdit ? '更新失败' : '创建失败'));
      }
    } catch (error) {
      toast.error('网络错误，请重试');
    } finally {
      setSubmitLoading(false);
    }
  };

  // 重置表单
  const resetForm = () => {
    setForm({
      id: null,
      trafficResetDay: 1,
      name: '',
      ipString: '',
      serverIp: '',
      portSta: 1000,
      portEnd: 65535,
      http: 0,
      tls: 0,
      socks: 0
    });
    setErrors({});
  };

  return (
    
      <div className="px-3 lg:px-6 py-8">
        {/* 页面头部 */}
        <div className="flex items-center justify-between mb-6">
        <div className="flex-1">
        </div>

        <Button
              size="sm"
              variant="flat"
              color="primary"
              onPress={handleAdd}
             
            >
              新增
            </Button>
     
        </div>

        {monitor !== "connected" && (
          <Alert className="mb-4" color="warning" variant="flat"
            title={monitor === "retrying" ? "实时监控已断开，正在重连" : "实时监控已断开，当前显示上次状态"}
            endContent={monitor === "disconnected" && (
              <Button size="sm" variant="flat" onPress={() => {
                reconnectAttemptsRef.current = 0;
                setMonitor("retrying");
                void initWebSocket();
              }}>重新连接</Button>
            )} />
        )}
        {/* 节点列表 */}
        {loading ? (
          <div className="flex items-center justify-center h-64">
            <div className="flex items-center gap-3">
              <Spinner size="sm" />
              <span className="text-default-600">正在加载...</span>
            </div>
          </div>
        ) : nodeList.length === 0 ? (
          <Card className="shadow-sm border border-gray-200 dark:border-gray-700">
            <CardBody className="text-center py-16">
              <div className="flex flex-col items-center gap-4">
                <div className="w-16 h-16 bg-default-100 rounded-full flex items-center justify-center">
                  <svg className="w-8 h-8 text-default-400" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                    <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={1.5} d="M5 12h14M5 12l4-4m-4 4l4 4" />
                  </svg>
                </div>
                <div>
                  <h3 className="text-lg font-semibold text-foreground">暂无节点配置</h3>
                  <p className="text-default-500 text-sm mt-1">还没有创建任何节点配置，点击上方按钮开始创建</p>
                </div>
              </div>
            </CardBody>
          </Card>
        ) : (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5 gap-4">
            {nodeList.map((node) => (
              <Card 
                key={node.id} 
                className="shadow-sm border border-divider hover:shadow-md transition-shadow duration-200"
              >
                <CardHeader className="pb-2">
                  <div className="flex justify-between items-start w-full">
                    <div className="flex-1 min-w-0">
                      <h3 className="font-semibold text-foreground truncate text-sm">{node.name}</h3>
                      <p className="text-xs text-default-500 truncate">{node.serverIp}</p>
                    </div>
                    <NodeStatus node={node} />
                  </div>
                </CardHeader>

                <CardBody className="pt-0 pb-3">
                  {/* 基础信息 */}
                  <div className="space-y-2 mb-4">
                    <div className="flex justify-between items-center text-sm min-w-0">
                      <span className="text-default-600 flex-shrink-0">入口IP</span>
                      <div className="text-right text-xs min-w-0 flex-1 ml-2">
                        {node.ip ? (
                          node.ip.split(',').length > 1 ? (
                            <span className="font-mono truncate block" title={node.ip.split(',')[0].trim()}>
                              {node.ip.split(',')[0].trim()} +{node.ip.split(',').length - 1}个
                            </span>
                          ) : (
                            <span className="font-mono truncate block" title={node.ip.trim()}>
                              {node.ip.trim()}
                            </span>
                          )
                        ) : '-'}
                      </div>
                    </div>
                    <div className="flex justify-between text-sm">
                      <span className="shrink-0 text-default-600">端口</span>
                      <span className="ml-2 break-all text-right text-xs">{node.portRange || `${node.portSta}-${node.portEnd}`}</span>
                    </div>
                    <div className="flex justify-between text-sm">
                      <span className="text-default-600">接入方式</span>
                      <span className="text-xs">
                        {hasIdentity(node) ? [node.management === 'mtls' ? 'mTLS' : '旧协议', node.version].filter(Boolean).join(' · ') : '-'}
                      </span>
                    </div>
                    <div className="flex justify-between text-sm">
                      <span className="text-default-600">开机时间</span>
                      <span className="text-xs">
                        {node.connectionStatus === 'online' && node.systemInfo 
                          ? formatUptime(node.systemInfo.uptime)
                          : '-'
                        }
                      </span>
                    </div>
                    <div className="flex min-h-6 items-center justify-between gap-1 text-sm">
                      <span className="shrink-0 text-default-600" title="以面板服务器的时间为准">时钟偏差</span>
                      {node.connectionStatus === 'online'
                        ? <ClockOffset sample={node.systemInfo?.clock} />
                        : <span className="text-xs">-</span>}
                    </div>
                  </div>

                  {/* 系统监控 */}
                  <div className="space-y-3 mb-4">
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <div className="flex justify-between text-xs mb-1">
                          <span>CPU</span>
                          <span className="font-mono">
                            {node.connectionStatus === 'online' && node.systemInfo 
                              ? `${node.systemInfo.cpuUsage.toFixed(1)}%` 
                              : '-'
                            }
                          </span>
                        </div>
                        <Progress
                          value={node.connectionStatus === 'online' && node.systemInfo ? node.systemInfo.cpuUsage : 0}
                          color={getProgressColor(
                            node.connectionStatus === 'online' && node.systemInfo ? node.systemInfo.cpuUsage : 0,
                            node.connectionStatus !== 'online'
                          )}
                          size="sm"
                          aria-label="CPU使用率"
                        />
                      </div>
                      <div>
                        <div className="flex justify-between text-xs mb-1">
                          <span>内存</span>
                          <span className="font-mono">
                            {node.connectionStatus === 'online' && node.systemInfo 
                              ? `${node.systemInfo.memoryUsage.toFixed(1)}%` 
                              : '-'
                            }
                          </span>
                        </div>
                        <Progress
                          value={node.connectionStatus === 'online' && node.systemInfo ? node.systemInfo.memoryUsage : 0}
                          color={getProgressColor(
                            node.connectionStatus === 'online' && node.systemInfo ? node.systemInfo.memoryUsage : 0,
                            node.connectionStatus !== 'online'
                          )}
                          size="sm"
                          aria-label="内存使用率"
                        />
                      </div>
                    </div>

                    <div className="grid grid-cols-2 gap-2 text-xs">
                      <div className="text-center p-2 bg-default-50 dark:bg-default-100 rounded">
                        <div className="text-default-600 mb-0.5">上传</div>
                        <div className="font-mono">
                          {node.connectionStatus === 'online' && node.systemInfo 
                            ? formatSpeed(node.systemInfo.uploadSpeed) 
                            : '-'
                          }
                        </div>
                      </div>
                      <div className="text-center p-2 bg-default-50 dark:bg-default-100 rounded">
                        <div className="text-default-600 mb-0.5">下载</div>
                        <div className="font-mono">
                          {node.connectionStatus === 'online' && node.systemInfo 
                            ? formatSpeed(node.systemInfo.downloadSpeed) 
                            : '-'
                          }
                        </div>
                      </div>
                    </div>

                    <div className="border-t border-divider pt-2">
                      <div className="mb-2 flex items-center justify-between text-xs">
                        <span className="font-medium text-foreground">月流量</span>
                        <span className="text-default-500">每月 {node.monthlyTraffic?.resetDay ?? 1} 日重置</span>
                      </div>
                      <div className="grid grid-cols-2 gap-2 text-center text-xs">
                        <div className="rounded bg-primary-50 p-2 dark:bg-primary-100/20">
                          <div className="mb-0.5 text-primary-600 dark:text-primary-400">↑ 上行</div>
                          <div className="font-mono">{formatTraffic(node.monthlyTraffic?.uploaded ?? 0)}</div>
                        </div>
                        <div className="rounded bg-success-50 p-2 dark:bg-success-100/20">
                          <div className="mb-0.5 text-success-600 dark:text-success-400">↓ 下行</div>
                          <div className="font-mono">{formatTraffic(node.monthlyTraffic?.downloaded ?? 0)}</div>
                        </div>
                      </div>
                    </div>
                  </div>

                  <div className="mt-auto grid grid-cols-[1fr_1.28fr_1fr] gap-1.5">
                    <Button size="sm" variant="flat" color="primary" className="min-w-0 gap-1 px-1"
                      startContent={<EditIcon className="h-3 w-3" />} onPress={() => handleEdit(node)}>
                      编辑
                    </Button>
                    <Button size="sm" variant="flat" color="success" className="min-w-0 gap-1 px-1"
                      isLoading={node.copyLoading}
                      startContent={
                        <svg aria-hidden="true" className="h-3 w-3 shrink-0" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                          <path d="M10 2v10m-4-4 4 4 4-4M3 13v4h14v-4" />
                        </svg>
                      }
                      onPress={() => handleCopyInstallCommand(node)}>
                      {installLabel[node.management]}
                    </Button>
                    {hasIdentity(node) ? (
                      <Button size="sm" variant="flat" color="warning" className="min-w-0 gap-1 px-1"
                        startContent={<svg aria-hidden="true" className="h-3 w-3" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="2"><circle cx="10" cy="10" r="8"/><path d="M4 4l12 12"/></svg>}
                        onPress={() => setAction({ kind: 'revoke', node })}>
                        吊销
                      </Button>
                    ) : (
                      <Button size="sm" variant="flat" color="danger" className="min-w-0 gap-1 px-1"
                        startContent={<DeleteIcon className="h-3 w-3" />}
                        onPress={() => setAction({ kind: 'delete', node })}>
                        删除
                      </Button>
                    )}
                  </div>
                </CardBody>
              </Card>
            ))}
          </div>
        )}

        {/* 新增/编辑节点对话框 */}
        <Modal 
          isOpen={dialogVisible} 
          onClose={() => setDialogVisible(false)}
          size="2xl"
          scrollBehavior="outside"
          backdrop="blur"
          placement="center"
        >
          <ModalContent>
            <ModalHeader className="text-xl font-bold">{dialogTitle}</ModalHeader>
            <ModalBody>
              <div className="space-y-4">
                <Input
                  label="节点名称"
                  placeholder="请输入节点名称"
                  value={form.name}
                  onChange={(e) => setForm(prev => ({ ...prev, name: e.target.value }))}
                  isInvalid={!!errors.name}
                  errorMessage={errors.name}
                  variant="bordered"
                />

                <Input
                  label="服务器IP"
                  placeholder="请输入服务器IP地址，如: 192.168.1.100 或 example.com"
                  value={form.serverIp}
                  onChange={(e) => setForm(prev => ({ ...prev, serverIp: e.target.value }))}
                  isInvalid={!!errors.serverIp}
                  errorMessage={errors.serverIp}
                  variant="bordered"
                />

                <Textarea
                  label="入口IP"
                  placeholder="一行一个IP地址或域名，例如:&#10;192.168.1.100&#10;example.com"
                  value={form.ipString}
                  onChange={(e) => setForm(prev => ({ ...prev, ipString: e.target.value }))}
                  isInvalid={!!errors.ipString}
                  errorMessage={errors.ipString}
                  variant="bordered"
                  minRows={3}
                  maxRows={5}
                  description="支持多个IP，每行一个地址"
                />

                <Divider />
                <h3 className="text-lg font-semibold">端口配置</h3>
                <div className="grid grid-cols-2 gap-4">
                  <Input
                    label="起始端口"
                    type="number"
                    placeholder="1000"
                    isDisabled={!!form.portRange?.trim()}
                    value={form.portSta.toString()}
                    onChange={(e) => setForm(prev => ({ ...prev, portSta: parseInt(e.target.value) || 1000 }))}
                    isInvalid={!!errors.portSta}
                    errorMessage={errors.portSta}
                    variant="bordered"
                    min={1}
                    max={65535}
                  />

                  <Input
                    label="结束端口"
                    type="number"
                    placeholder="65535"
                    isDisabled={!!form.portRange?.trim()}
                    value={form.portEnd.toString()}
                    onChange={(e) => setForm(prev => ({ ...prev, portEnd: parseInt(e.target.value) || 65535 }))}
                    isInvalid={!!errors.portEnd}
                    errorMessage={errors.portEnd}
                    variant="bordered"
                    min={1}
                    max={65535}
                  />
                </div>

                <Input label="自定义可用端口" placeholder="1000-2000,8443" variant="bordered"
                  description="填写后覆盖起止端口，留空使用连续范围"
                  isInvalid={!!errors.portRange} errorMessage={errors.portRange}
                  maxLength={1024} value={form.portRange ?? ""}
                  onValueChange={portRange => setForm(prev => ({ ...prev, portRange }))} />
                <Divider />
                <h3 className="text-lg font-semibold">流量与入站</h3>
                <Select
                  label="月流量重置日"
                  variant="bordered"
                  disallowEmptySelection
                  selectedKeys={[String(form.trafficResetDay)]}
                  onSelectionChange={keys => {
                    const day = Number(Array.from(keys)[0]);
                    if (day >= 1 && day <= 31) setForm(prev => ({ ...prev, trafficResetDay: day }));
                  }}
                  description="北京时间 00:00 重置，短月取月末。修改日期保留当前用量。"
                >
                  {Array.from({ length: 31 }, (_, i) => (
                    <SelectItem key={String(i + 1)}>{`每月 ${i + 1} 日`}</SelectItem>
                  ))}
                </Select>
                <fieldset className="space-y-2">
                  <legend className="text-sm font-medium">TCP 入站协议</legend>
                  <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                    {(['http', 'tls', 'socks'] as const).map(key => {
                      const allowed = form[key] === 0;
                      return (
                        <div key={key} className="flex items-center justify-between gap-2 rounded-lg border border-divider px-3 py-2 sm:flex-col sm:items-start sm:py-3">
                          <span className="text-sm font-medium">{key.toUpperCase()}</span>
                          <Switch
                            size="sm"
                            color="success"
                            aria-label={key.toUpperCase() + ' 允许入站'}
                            isSelected={allowed}
                            isDisabled={submitLoading}
                            onValueChange={value => setForm(prev => ({ ...prev, [key]: value ? 0 : 1 }))}
                            classNames={{ base: "flex-row-reverse gap-2", label: "text-xs" }}
                          >
                            {allowed ? '允许入站' : '禁止入站'}
                          </Switch>
                        </div>
                      );
                    })}
                  </div>
                  <p className="text-xs text-default-500">
                    仅影响新连接，离线设置将在下次接入时同步。
                  </p>
                  {(form.http || form.tls || form.socks) ? (
                    <Alert color="warning" variant="flat" description="建议仅在入口节点限制协议，限制出口节点可能影响转发。" />
                  ) : null}
                </fieldset>
              </div>
            </ModalBody>
            <ModalFooter>
              <Button
                variant="light"
                onPress={() => setDialogVisible(false)}
              >
                取消
              </Button>
              <Button
                color="primary"
                onPress={handleSubmit}
                isLoading={submitLoading}
              >
                {submitLoading ? '提交中...' : '确定'}
              </Button>
            </ModalFooter>
          </ModalContent>
        </Modal>

        <Modal
          isOpen={!!action}
          onClose={() => { if (!processing) setAction(null); }}
          isDismissable={!processing}
          isKeyboardDismissDisabled={processing}
          hideCloseButton={processing}
          size="lg"
          backdrop="blur"
          placement="center"
          scrollBehavior="inside"
        >
          <ModalContent>
            <ModalHeader className="text-xl font-bold">
              {revoking ? '吊销接入凭据' : blocked ? '节点仍在使用' : '删除节点'}
            </ModalHeader>
            <ModalBody className="gap-3">
              {action && (
                <div className="flex items-center justify-between gap-3 rounded-lg bg-default-100 p-3">
                  <div className="min-w-0">
                    <div className="break-all text-sm font-semibold">{action.node.name}</div>
                    <div className="break-all font-mono text-xs text-default-500">{action.node.serverIp}</div>
                  </div>
                  <NodeStatus node={action.node} />
                </div>
              )}
              {revoking ? (
                <>
                  <p className="text-sm">断开管理连接，作废当前凭据和安装邀请。节点配置和月流量会保留。</p>
                  <p className="text-sm text-default-500">之后可重新接入或删除节点。吊销不会卸载 Agent，已有转发可能继续运行。</p>
                  {action?.node.inUse && <Alert variant="flat" color="warning" description="此节点仍被隧道引用。吊销可能影响链路，删除前需先解除引用。" />}
                </>
              ) : blocked ? (
                <p className="text-sm">请先在隧道管理中移除引用该节点的隧道，再删除节点。</p>
              ) : (
                <p className="text-sm">节点配置和月流量将永久删除，未使用的安装邀请也会失效。此操作不会卸载服务器上的 Agent。</p>
              )}
            </ModalBody>
            <ModalFooter>
              <Button variant="light" isDisabled={processing} onPress={() => setAction(null)}>{blocked ? '关闭' : '取消'}</Button>
              {!blocked && (
                <Button color={revoking ? 'warning' : 'danger'} isLoading={processing} onPress={confirmAction}>
                  {revoking ? '确认吊销' : '确认删除'}
                </Button>
              )}
            </ModalFooter>
          </ModalContent>
        </Modal>

        <Modal 
          isOpen={installation !== null}
          onClose={closeInstall}
          size="2xl"
          scrollBehavior="outside"
          backdrop="blur"
          placement="center"
        >
          <ModalContent>
            <ModalHeader className="flex flex-col gap-1">
              <h2 className="text-xl font-bold">安全接入</h2>
              <p className="break-all text-sm font-normal text-default-500">{installation?.name}</p>
            </ModalHeader>
            <ModalBody className="gap-4">
              {installation?.enrolled ? <Alert color="success" title="节点已安全接入" /> : <>
              <div className="flex items-center justify-between gap-3">
                <h3 className="text-sm font-semibold">节点安装命令</h3>
                <Chip size="sm" color="warning" variant="flat">10 分钟内有效</Chip>
              </div>
              <Textarea
                aria-label="节点安装命令"
                value={installation?.command ?? ''}
                isReadOnly
                variant="bordered"
                minRows={4}
                maxRows={5}
                classNames={{ input: "font-mono text-xs break-all" }}
                description="在对应节点用 root 执行，请勿分享命令。"
              />
              {installation?.local ? (
                <Alert variant="flat" color="warning" description="请先将已核验的 install.sh 放在节点当前目录。" />
              ) : (
                <p className="text-sm text-default-600">自动下载并校验脚本和 Agent。缺少校时服务时会尝试安装 Chrony。重新接入会保留隧道和端口，现有连接可能中断。</p>
              )}
              </>}
              <Divider />
              <div className="space-y-2">
                <h3 className="text-sm font-semibold">CA 指纹（SHA-256）</h3>
                <code className="block select-all break-all rounded-lg bg-default-100 p-3 text-xs">{installation?.fingerprint}</code>
                <p className="text-xs text-default-500">首次安装前，请与面板启动日志中的指纹核对。</p>
              </div>
            </ModalBody>
            <ModalFooter>
              <Button
                variant="light"
                onPress={closeInstall}
              >
                关闭
              </Button>
              {!installation?.enrolled && <Button color="primary" onPress={handleManualCopy}>复制安装命令</Button>}
            </ModalFooter>
          </ModalContent>
        </Modal>
      </div>
    
  );
}
