import { useEffect, useState } from "react";
import { Alert } from "@heroui/alert";
import { Button } from "@heroui/button";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Chip } from "@heroui/chip";
import { Modal, ModalBody, ModalContent, ModalFooter, ModalHeader } from "@heroui/modal";
import { Spinner } from "@heroui/spinner";
import { diagnoseForward, diagnoseTunnel } from "@/api";

type Probe = {
  success: boolean;
  description: string;
  nodeName: string;
  targetIp?: string;
  targetPort?: number;
  message?: string;
  averageTime?: number;
  packetLoss?: number;
};

function quality(ms: number, loss: number) {
  if (ms < 30 && loss === 0) return "优秀";
  if (ms < 50 && loss === 0) return "很好";
  if (ms < 100 && loss < 1) return "良好";
  if (ms < 150 && loss < 2) return "一般";
  if (ms < 200 && loss < 5) return "较差";
  return "很差";
}

type Props = {
  kind: "tunnel" | "forward";
  target: { id: number; name: string; type?: number };
  onClose: () => void;
};

export function DiagnosisModal({ kind, target, onClose }: Props) {
  const [attempt, setAttempt] = useState(0);
  const [results, setResults] = useState<Probe[]>();
  const [error, setError] = useState("");
  const tunnel = kind === "tunnel";
  const loading = !error && !results;

  useEffect(() => {
    const controller = new AbortController();
    const diagnose = tunnel ? diagnoseTunnel : diagnoseForward;
    setError("");
    setResults(undefined);
    void diagnose(target.id, controller.signal).then(response => {
      if (controller.signal.aborted) return;
      if (response.code !== 0) setError(response.msg || "诊断失败，请重试");
      else setResults(response.data?.results ?? []);
    });
    return () => controller.abort();
  }, [tunnel, target.id, attempt]);

  return (
    <Modal isOpen onClose={onClose} size="2xl" scrollBehavior="inside" backdrop="blur" placement="center">
      <ModalContent>
        <ModalHeader className="flex flex-col gap-1">
          <h2 className="text-xl font-bold">{tunnel ? "隧道" : "转发"}诊断结果</h2>
          <div className="flex items-center gap-2">
            <span className="truncate text-sm text-default-500">{target.name}</span>
            <Chip variant="flat" size="sm" color="primary">
              {tunnel ? (target.type === 1 ? "端口转发" : "隧道转发") : "转发服务"}
            </Chip>
          </div>
        </ModalHeader>
        <ModalBody>
          {loading && <Spinner className="py-16" label="正在诊断..." />}
          {error && <Alert color="warning" title={error} />}
          {results?.length === 0 && <p className="py-8 text-center text-default-500">暂无诊断数据</p>}
          {results?.map((probe, index) => {
            const { averageTime, packetLoss, targetIp, targetPort } = probe;
            const host = targetPort && targetIp?.includes(":") && !targetIp.startsWith("[") ? `[${targetIp}]` : targetIp;
            return (
              <Card key={index} className="border border-divider shadow-sm">
                <CardHeader className="justify-between gap-2">
                  <div className="min-w-0 break-words">
                    <h4 className="font-semibold">{probe.description}</h4>
                    <p className="text-sm text-default-500">{probe.nodeName}</p>
                  </div>
                  <Chip color={probe.success ? "success" : "danger"} variant="flat">{probe.success ? "成功" : "失败"}</Chip>
                </CardHeader>
                <CardBody className="gap-3 pt-0">
                  {probe.success && averageTime != null && packetLoss != null && (
                    <div className="grid grid-cols-3 gap-2 text-center text-sm">
                      <div><strong className="block text-primary">{averageTime.toFixed(0)} ms</strong>平均延迟</div>
                      <div><strong className="block text-warning">{packetLoss.toFixed(1)}%</strong>丢包率</div>
                      <div><strong className="block">{quality(averageTime, packetLoss)}</strong>连接质量</div>
                    </div>
                  )}
                  {host && <p className="break-all text-sm text-default-500">目标地址 <code>{host}{targetPort ? ":" + targetPort : ""}</code></p>}
                  {!probe.success && <Alert color="danger" title="错误详情" description={probe.message} />}
                </CardBody>
              </Card>
            );
          })}
        </ModalBody>
        <ModalFooter>
          <Button variant="light" onPress={onClose}>关闭</Button>
          <Button color="primary" isLoading={loading} onPress={() => setAttempt(n => n + 1)}>重新诊断</Button>
        </ModalFooter>
      </ModalContent>
    </Modal>
  );
}
