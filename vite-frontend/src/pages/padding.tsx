import { useEffect, useState } from "react";
import { Chip } from "@heroui/chip";
import { Spinner } from "@heroui/spinner";
import { DeleteIcon, EditIcon, PlusIcon } from "@/components/icons";
import { Button } from "@heroui/button";
import { Input, Textarea } from "@heroui/input";
import { Modal, ModalBody, ModalContent, ModalFooter, ModalHeader } from "@heroui/modal";
import { Select, SelectItem } from "@heroui/select";
import toast from "react-hot-toast";
import Network from "@/api/network";

export type Policy = {
  id: number;
  name: string;
  mode: string;
  poolSize: number;
  minutes: number;
  revision: number;
  text: string;
  md5: string;
  pending: number;
  warning: boolean;
};

type Draft = Pick<Policy, "mode" | "name" | "text"> & Partial<Pick<Policy, "id" | "revision">> & {
  minutes: number | string;
  poolSize: number | string;
};

const initial: Draft = { name: "", mode: "random", poolSize: 5, minutes: 360, text: "" };
export const listPolicies = (signal?: AbortSignal) => Network.post<Policy[]>("/padding/list", {}, signal);

const modes: Record<string, string> = { random: "随机生成", pool: "策略池", custom: "自定义" };

export function PaddingEditor({ policies, onChange }: { policies: Policy[]; onChange: (value: Policy[]) => void }) {
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState<Draft>();
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState<{ action: "delete" | "save"; item: Draft }>();

  const [refresh, setRefresh] = useState(0);
  const [listing, setListing] = useState(false);
  const [polling, setPolling] = useState(false);
  const pending = policies.some(policy => policy.pending > 0);
  const editing = !!form || !!confirm;

  useEffect(() => {
    if (!open || busy || editing) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const refreshList = async (remaining: number) => {
      const result = await listPolicies(controller.signal);
      if (controller.signal.aborted) return;
      setListing(false);
      if (result.code !== 0) {
        setPolling(false);
        toast.error(result.msg || "策略加载失败");
        return;
      }
      const items = result.data || [];
      onChange(items);
      const retry = remaining > 0 && items.some(policy => policy.pending > 0);
      setPolling(retry);
      if (retry) timer = window.setTimeout(() => void refreshList(remaining - 1), 2500);
    };
    setListing(true);
    void refreshList(5);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [open, refresh, busy, editing, onChange]);

  const close = () => {
    if (busy) return;
    setConfirm(undefined);
    setForm(undefined);
    setOpen(false);
  };

  const request = async (action: "save" | "rotate" | "delete", item: Draft) => {
    if (busy) return;
    setBusy(true);
    try {
      if (action === "save" && item?.mode === "custom" && !confirm) {
        const check = await Network.post<{ warning: boolean }>("/padding/validate", { text: item.text });
        if (check.code !== 0) return toast.error(check.msg);
        if (check.data?.warning) {
          setConfirm({ action, item });
          return;
        }
      }
      const body = action === "save" ? {
        ...item, minutes: item.mode === "custom" ? 0 : Number(item.minutes),
        poolSize: item.mode === "pool" ? Number(item.poolSize) : undefined
      } : { id: item.id, revision: item.revision };
      const response = await Network.post<Policy[]>("/padding/" + action, body);
      setConfirm(undefined);
      if (response.code !== 0) return toast.error(response.msg);
      onChange(response.data || []);
      setForm(undefined);
      toast.success(action === "delete" ? "策略已删除" : action === "rotate" ? "策略已轮换" : "策略已保存");
    } catch {
      toast.error("策略请求失败，请刷新查看");
    } finally {
      setBusy(false);
    }
  };

  const validNumber = (value: string | number, min: number, max: number) =>
    /^\d+$/.test(String(value)) && Number(value) >= min && Number(value) <= max;
  const valid = form && form.name.trim() && (form.mode === "custom" ? form.text.trim()
    : validNumber(form.minutes, 0, 525600) && (form.mode !== "pool" || validNumber(form.poolSize, 2, 20)));

  const deleting = confirm?.action === "delete";
  const heading = confirm ? (deleting ? "删除策略" : "确认分片规则")
    : form ? (form.id ? "编辑策略" : "新增策略") : "Padding 策略";

  return (
    <>
      <Button size="sm" variant="flat"
        onPress={() => setOpen(true)}>
        Padding 策略
      </Button>
      <Modal isOpen={open} onClose={close} isDismissable={!busy} isKeyboardDismissDisabled={busy}
        size={confirm ? "lg" : "2xl"} backdrop="blur" placement="center" scrollBehavior="inside">
        <ModalContent>
          <ModalHeader className="text-xl font-bold">{heading}</ModalHeader>
          <ModalBody>
            {confirm ? (
              <p className="break-words text-sm">
                {deleting
                  ? <>确定删除策略 <strong>{confirm.item.name}</strong> 吗？此操作不可恢复。</>
                  : <>策略 <strong>{confirm.item.name}</strong> 含固定长度或超过 1400 字节的分片，仍要保存吗？</>}
              </p>
            ) : form ? (
              <div className="space-y-4">
                <Input variant="bordered" label="策略名称" placeholder="请输入策略名称" value={form.name}
                  isDisabled={busy} maxLength={100} onValueChange={name => setForm({ ...form, name })} />
                <Select variant="bordered" label="策略模式" selectedKeys={[form.mode]} disallowEmptySelection
                  isDisabled={busy} onSelectionChange={keys => {
                    const mode = String(Array.from(keys)[0]);
                    if (modes[mode]) setForm({ ...form, mode });
                  }}>
                  {Object.entries(modes).map(([key, label]) => <SelectItem key={key}>{label}</SelectItem>)}
                </Select>
                {form.mode === "custom" ? (
                  <Textarea variant="bordered" label="分片规则" classNames={{ input: "font-mono" }}
                    isDisabled={busy} minRows={6} maxLength={65535} placeholder={"stop=2\n0=80-320\n1=160-480"}
                    value={form.text} onValueChange={text => setForm({ ...form, text })} />
                ) : (
                  <div className={form.mode === "pool" ? "grid gap-4 sm:grid-cols-2" : ""}>
                    {form.mode === "pool" && (
                      <Input variant="bordered" type="number" min={2} max={20} label="策略池大小"
                        description="可选 2–20 个策略" isDisabled={busy} value={String(form.poolSize)}
                        onValueChange={v => setForm({ ...form, poolSize: v })} />
                    )}
                    <Input variant="bordered" label="自动轮换间隔" type="number" isDisabled={busy}
                      endContent={<span className="text-sm text-default-500">分钟</span>}
                      description="填 0 关闭自动轮换" min={0} max={525600} value={String(form.minutes)}
                      onValueChange={v => setForm({ ...form, minutes: v })} />
                  </div>
                )}
                {form.id && <p className="text-sm text-default-500">保存后会更新已绑定链路的策略。</p>}
              </div>
            ) : policies.length === 0 ? (
              <div className="rounded-xl border border-divider px-4 py-10 text-center">
                {listing ? <Spinner size="sm" /> : (
                  <>
                    <h3 className="font-semibold">暂无 Padding 策略</h3>
                    <p className="mt-1 text-sm text-default-500">新增策略后，可在多跳链路中为每一跳选择 PTLS。</p>
                  </>
                )}
              </div>
            ) : (
              <div className="grid gap-4 sm:grid-cols-2">
                {pending && <p className="text-sm text-default-500 sm:col-span-2">
                  {polling || listing ? "正在等待节点确认，状态将自动刷新。" : "仍有节点未确认，重连后会补发。可手动刷新查看。"}
                </p>}
                {policies.map(item => (
                  <section className="flex min-w-0 flex-col gap-3 rounded-xl border border-divider p-3 shadow-sm" key={item.id}>
                    <div className="flex items-center justify-between gap-2">
                      <h3 className="min-w-0 truncate text-sm font-semibold" title={item.name}>{item.name}</h3>
                      <Chip size="sm" variant="flat" color="primary">{modes[item.mode]}</Chip>
                    </div>
                    <div className="space-y-2 text-xs">
                      <div className="flex justify-between">
                        <span className="text-default-500">轮换方式</span>
                        <span>{item.minutes ? '每 ' + item.minutes + ' 分钟' : '手动'}</span>
                      </div>
                      <div className="flex justify-between">
                        <span className="text-default-500">待确认监听端</span>
                        <span>{item.pending} 个</span>
                      </div>
                    </div>
                    <details className="rounded-lg bg-default-100 p-2 text-xs">
                      <summary className="cursor-pointer">当前规则</summary>
                      <code className="mt-2 block break-all text-default-500">{item.md5}</code>
                      <pre className="mt-2 max-h-40 overflow-auto">{item.text}</pre>
                    </details>
                    <div className="mt-auto flex gap-1.5">
                      <Button size="sm" variant="flat" color="primary" className="min-w-0 flex-1 px-1"
                        startContent={<EditIcon className="h-3 w-3" />} isDisabled={busy}
                        onPress={() => setForm({ ...item, poolSize: item.poolSize || 5 })}>编辑</Button>
                      {item.mode !== "custom" && (
                        <Button size="sm" variant="flat" color="warning" className="min-w-0 flex-1 px-1"
                          isDisabled={busy} onPress={() => void request("rotate", item)}>立即轮换</Button>
                      )}
                      <Button size="sm" variant="flat" color="danger" className="min-w-0 flex-1 px-1"
                        startContent={<DeleteIcon className="h-3 w-3" />} isDisabled={busy}
                        onPress={() => setConfirm({ action: "delete", item })}>删除</Button>
                    </div>
                  </section>
                ))}
              </div>
            )}
          </ModalBody>
          <ModalFooter>
            {confirm ? (
              <>
                <Button variant="light" isDisabled={busy} onPress={() => setConfirm(undefined)}>取消</Button>
                <Button color={deleting ? "danger" : "primary"} isLoading={busy}
                  onPress={() => void request(confirm.action, confirm.item)}>{deleting ? "确认删除" : "确认保存"}</Button>
              </>
            ) : form ? (
              <>
                <Button variant="light" isDisabled={busy} onPress={() => setForm(undefined)}>取消</Button>
                <Button color="primary" isLoading={busy} isDisabled={!valid}
                  onPress={() => void request("save", form)}>保存</Button>
              </>
            ) : (
              <>
                <Button variant="light" isLoading={listing} isDisabled={busy} onPress={() => setRefresh(n => n + 1)}>刷新</Button>
                <Button color="primary" isDisabled={busy} startContent={<PlusIcon className="h-4 w-4" />}
                  onPress={() => setForm(initial)}>新增策略</Button>
              </>
            )}
          </ModalFooter>
        </ModalContent>
      </Modal>
    </>
  );
}
