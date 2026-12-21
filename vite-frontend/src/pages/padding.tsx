import { useState } from "react";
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

type Draft = Pick<Policy, "mode" | "minutes" | "name" | "poolSize" | "text"> & Partial<Pick<Policy, "id" | "revision">>;

const initial: Draft = { name: "", mode: "random", poolSize: 5, minutes: 360, text: "" };
export const listPolicies = () => Network.post<Policy[]>("/padding/list");

export function PaddingEditor({ policies, onChange }: { policies: Policy[]; onChange: (value: Policy[]) => void }) {
  const [open, setOpen] = useState(false);
  const [form, setForm] = useState<Draft>();
  const [busy, setBusy] = useState(false);

  const request = async (action: "save" | "rotate" | "delete" | "list", item?: Draft) => {
    if (busy) return;
    if (action === "delete" && !window.confirm("删除未使用的策略？")) return;
    setBusy(true);
    try {
      if (action === "save" && item?.mode === "custom") {
        const check = await Network.post<{ warning: boolean }>("/padding/validate", { text: item.text });
        if (check.code !== 0) return toast.error(check.msg);
        if (check.data?.warning && !window.confirm("存在固定长度或超过 1400 字节的分片，仍要保存吗？")) return;
      }
      const body = action === "save" ? item : { id: item?.id, revision: item?.revision };
      const response = await Network.post<Policy[]>("/padding/" + action, body);
      if (response.code !== 0) return toast.error(response.msg);
      onChange(response.data || []);
      setForm(undefined);
      if (action !== "list") toast.success(action === "delete" ? "策略已删除" : "已保存，刷新可查看节点确认情况");
    } catch {
      toast.error("策略请求失败，请刷新查看");
    } finally {
      setBusy(false);
    }
  };

  return <>
    <Button size="sm" variant="flat" onPress={() => { setOpen(true); void request("list"); }}>Padding 策略</Button>
    <Modal isOpen={open} onClose={() => { setOpen(false); setForm(undefined); }} size="2xl" scrollBehavior="inside">
      <ModalContent>
        <ModalHeader>{form ? "配置 Padding 策略" : "Padding 策略"}</ModalHeader>
        <ModalBody>
          {form ? <>
            <Input label="名称" value={form.name} maxLength={100} onValueChange={name => setForm({ ...form, name })} />
            <Select label="策略模式" selectedKeys={[form.mode]} disallowEmptySelection
              onChange={e => setForm({ ...form, mode: e.target.value, minutes: e.target.value === "custom" ? 0 : form.minutes })}>
              <SelectItem key="random">每次随机生成</SelectItem>
              <SelectItem key="pool">从策略池顺序轮换</SelectItem>
              <SelectItem key="custom">自定义，手动更新</SelectItem>
            </Select>
            {form.mode === "pool" && <Input type="number" min={2} max={20} label="池大小（2–20）"
              value={String(form.poolSize)} onValueChange={v => setForm({ ...form, poolSize: Number(v) })} />}
            {form.mode !== "custom" ? <Input label="自动轮换间隔（分钟，0 关闭）" type="number"
              description="保存会重新生成策略，并更新已绑定的链路" min={0} value={String(form.minutes)}
              onValueChange={v => setForm({ ...form, minutes: Number(v) })} /> :
              <Textarea label="分片规则" classNames={{ input: "font-mono" }} minRows={6} maxLength={65535}
                placeholder={"stop=2\n0=80-320\n1=160-480"} value={form.text}
                onValueChange={text => setForm({ ...form, text })} />}
          </> : <>
            {!policies.length && !busy && <p>创建策略后，可在安全链路的每一跳选择 ptls。</p>}
            {policies.map(p => <section className="space-y-2 rounded-xl border border-default-200 p-3" key={p.id}>
              <div className="break-all font-medium">{p.name} · {p.mode} · {p.minutes ? p.minutes + " 分钟" : "手动"}</div>
              <div className="text-xs text-default-500">待确认 {p.pending} 个监听端 · {p.md5.slice(0, 12)}</div>
              <details><summary className="cursor-pointer text-sm">当前规则</summary>
                <pre className="overflow-auto py-2 text-xs">{p.text}</pre></details>
              <div className="flex gap-2">
                {p.mode !== "custom" && <Button size="sm" color="primary" isDisabled={busy}
                  onPress={() => void request("rotate", p)}>立即轮换</Button>}
                <Button size="sm" isDisabled={busy} onPress={() => setForm({ ...p, poolSize: p.poolSize || 5 })}>编辑</Button>
                <Button size="sm" color="danger" variant="light" isDisabled={busy}
                  onPress={() => void request("delete", p)}>删除</Button>
              </div>
            </section>)}
          </>}
        </ModalBody>
        <ModalFooter>
          {form ? <>
            <Button variant="light" onPress={() => setForm(undefined)}>取消</Button>
            <Button color="primary" isLoading={busy} onPress={() => void request("save", form)}>保存</Button>
          </> : <>
            <Button variant="light" isLoading={busy} onPress={() => void request("list")}>刷新</Button>
            <Button color="primary" isDisabled={busy} onPress={() => setForm(initial)}>新增策略</Button>
          </>}
        </ModalFooter>
      </ModalContent>
    </Modal>
  </>;
}
