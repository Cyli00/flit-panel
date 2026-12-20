import { useEffect, useRef, useState } from "react";
import { Button } from "@heroui/button";
import {
  Modal,
  ModalBody,
  ModalContent,
  ModalFooter,
  ModalHeader,
} from "@heroui/modal";
import { toast } from "react-hot-toast";

import {
  manageSubscription,
  subscriptionEndpoint,
  type SubscriptionStatus,
} from "@/api";

export function SubscriptionModal({ onClose }: { onClose: () => void }) {
  const [status, setStatus] = useState<SubscriptionStatus>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const pending = useRef(false);

  useEffect(() => {
    let disposed = false;

    void manageSubscription("status")
      .then((result) => {
        if (disposed) return;
        if (result.code === 0) setStatus(result.data);
        else setError(result.msg);
      })
      .catch(() => {
        if (!disposed) setError("无法读取订阅状态");
      });

    return () => {
      disposed = true;
    };
  }, []);

  const update = async (action: "issue" | "revoke") => {
    if (!status || pending.current) return;
    pending.current = true;
    setBusy(true);
    try {
      const result = await manageSubscription(action, status.revision);

      if (result.code !== 0) {
        setError(result.msg);

        return;
      }
      setStatus(result.data);
      setConfirm(false);
      if (action === "revoke") toast.success("订阅凭据已吊销");
    } catch {
      setError("未收到确认，请重新打开查看状态");
    } finally {
      pending.current = false;
      setBusy(false);
    }
  };

  const auth = status?.token ? `Bearer ${status.token}` : "";
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(auth);
      toast.success("已复制 Authorization 请求头的值");
    } catch {
      toast.error("请在文本框中手动复制");
    }
  };

  return (
    <Modal
      isOpen
      isDismissable={!busy}
      isKeyboardDismissDisabled={busy}
      scrollBehavior="inside"
      onClose={() => {
        if (!pending.current) onClose();
      }}
    >
      <ModalContent>
        <ModalHeader>流量订阅</ModalHeader>
        <ModalBody className="text-sm">
          {error ? (
            <p role="alert">{error}</p>
          ) : !status ? (
            <p>正在读取订阅状态…</p>
          ) : confirm ? (
            <p>吊销后，使用当前凭据的订阅客户端将无法查询流量。</p>
          ) : (
            <>
              <label className="flex flex-col gap-1">
                订阅地址
                <input
                  readOnly
                  className="bg-default-100 rounded-lg p-2"
                  value={subscriptionEndpoint()}
                  onFocus={(event) => event.target.select()}
                />
              </label>
              {auth ? (
                <>
                  <label className="flex flex-col gap-1">
                    Authorization 请求头
                    <textarea
                      readOnly
                      className="bg-default-100 break-all rounded-lg p-2 font-mono"
                      rows={3}
                      value={auth}
                      onFocus={(event) => event.target.select()}
                    />
                  </label>
                  <p>
                    只显示这一次。请在支持自定义请求头的客户端通过 HTTPS
                    使用，勿将凭据放进网址。
                  </p>
                </>
              ) : status.active ? (
                <p>订阅凭据已启用。如需更换，请先吊销现有凭据。</p>
              ) : (
                <p>
                  凭据只能查询本账号的流量和到期时间。生成后，旧的账号密码订阅将停止工作。
                </p>
              )}
            </>
          )}
        </ModalBody>
        <ModalFooter>
          <Button
            isDisabled={busy}
            variant="flat"
            onPress={() => (confirm ? setConfirm(false) : onClose())}
          >
            {confirm ? "取消" : "关闭"}
          </Button>
          {!error &&
            status &&
            (confirm ? (
              <Button
                color="danger"
                isLoading={busy}
                onPress={() => update("revoke")}
              >
                确认吊销
              </Button>
            ) : auth ? (
              <Button color="primary" onPress={copy}>
                复制请求头值
              </Button>
            ) : status.active ? (
              <Button
                color="danger"
                variant="flat"
                onPress={() => setConfirm(true)}
              >
                吊销凭据
              </Button>
            ) : (
              <Button
                color="primary"
                isLoading={busy}
                onPress={() => update("issue")}
              >
                生成只读凭据
              </Button>
            ))}
        </ModalFooter>
      </ModalContent>
    </Modal>
  );
}
