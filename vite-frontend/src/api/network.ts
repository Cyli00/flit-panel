import axios from 'axios';
import { getPanelAddresses, isWebViewFunc, panelApiBase } from '@/utils/panel';

interface PanelAddress {
  address: string;
  inx: boolean;
}

interface ApiResponse<T> {
  code: number;
  msg: string;
  data: T;
}

const ownerKey = 'flit_panel_api';
const publicRequests = new Set(['/user/login', '/config/get', '/captcha/check', '/captcha/generate', '/captcha/verify']);
let activeBase = '';
let requests = new AbortController();

export const panelBase = () => activeBase;

function clearSession() {
  for (const key of ['token', 'admin', 'role_id', 'name', ownerKey]) localStorage.removeItem(key);
  for (const key of Object.keys(localStorage)) {
    if (key.startsWith('vite_config_')) localStorage.removeItem(key);
  }
}

function selectPanel(next: string) {
  const owner = localStorage.getItem(ownerKey);
  const unbound = !owner && localStorage.getItem('token') &&
    (isWebViewFunc() || next !== panelApiBase(window.location.origin));
  if (unbound || (owner && owner !== next) || (activeBase && activeBase !== next)) clearSession();
  if (next === activeBase) return;
  requests.abort();
  requests = new AbortController();
  activeBase = next;
}

export function reinitializeBaseURL() {
  if (!isWebViewFunc()) {
    selectPanel(panelApiBase(import.meta.env.VITE_API_BASE || window.location.origin));
    return;
  }
  if (activeBase) selectPanel('');
  (window as any).setAddresses = (addresses: PanelAddress[]) => {
    const selected = Array.isArray(addresses) ? addresses.filter(item => item?.inx) : [];
    selectPanel(selected.length === 1 ? panelApiBase(selected[0].address) : '');
  };
  getPanelAddresses('setAddresses');
}

reinitializeBaseURL();

function expired(token: string | null) {
  if (token && token === localStorage.getItem('token')) clearSession();
  if (window.location.pathname !== '/') window.location.replace('/');
}

async function post<T = any>(path: string, data: unknown = {}, cancel?: AbortSignal): Promise<ApiResponse<T>> {
  const base = activeBase;
  const panelSignal = requests.signal;
  const signal = cancel && AbortSignal.any ? AbortSignal.any([panelSignal, cancel]) : cancel ?? panelSignal;
  const failure = (msg: string, code = -1) => ({ code, msg, data: null as T });
  if (!base) return failure('请设置 HTTPS 面板地址，HTTP 仅支持本机回环地址');
  const owner = localStorage.getItem(ownerKey);
  const token = localStorage.getItem('token');
  const bound = owner === base || (!owner && !isWebViewFunc() && base === panelApiBase(window.location.origin));
  const secured = !publicRequests.has(path);
  if (secured && (!token || !bound)) {
    expired(null);
    return failure('请重新登录', 401);
  }
  const changed = () => {
    if (panelSignal.aborted || signal.aborted) return true;
    const current = localStorage.getItem('token');
    if (secured && !current) expired(null);
    return secured && current !== token;
  };
  try {
    const response = await axios.post<ApiResponse<T>>(path, data, {
      baseURL: base,
      timeout: 30000,
      signal,
      headers: secured && token ? { Authorization: token } : {}
    });
    if (changed()) return failure('面板或会话已切换');
    const result = response.data;
    if (secured && result.code === 401) expired(token);
    return result;
  } catch (error) {
    if (changed()) return failure('面板或会话已切换');
    if (secured && axios.isAxiosError(error) && error.response?.status === 401) {
      expired(token);
      return failure('登录已过期', 401);
    }
    return failure('无法访问面板，请检查网络与可信来源设置');
  }
}

export function saveLogin(base: string, user: { token: string; name: string; role_id: number }) {
  if (!base || base !== activeBase) return false;
  localStorage.removeItem('token');
  localStorage.setItem(ownerKey, base);
  localStorage.setItem('role_id', String(user.role_id));
  localStorage.setItem('name', user.name);
  localStorage.setItem('admin', String(user.role_id === 0));
  localStorage.setItem('token', user.token);
  return true;
}

export default { post };
