


// 获取面板地址列表
export async function getPanelAddresses(callback: string = "setPanelAddresses"){
    if ((window as any).JsInterface && (window as any).JsInterface.getPanelAddresses) {
        (window as any).JsInterface.getPanelAddresses(callback);
    } else if ((window as any).webkit && (window as any).webkit.messageHandlers) {
        (window as any).webkit.messageHandlers.getPanelAddresses.postMessage(callback);
    }

}

// 保存面板地址
export async function savePanelAddress(name: string, address: string){
    if ((window as any).JsInterface) {
        (window as any).JsInterface.savePanelAddress(name, address);
    } else if ((window as any).webkit && (window as any).webkit.messageHandlers) {
        (window as any).webkit.messageHandlers.savePanelAddress.postMessage({ name, address });
    }
}

// 设置当前面板地址
export async function setCurrentPanelAddress(name: string) {
    if ((window as any).JsInterface) {
        (window as any).JsInterface.setCurrentPanelAddress(name);
    } else if ((window as any).webkit && (window as any).webkit.messageHandlers) {
        (window as any).webkit.messageHandlers.setCurrentPanelAddress.postMessage({ name });
    }
}

// 删除面板地址
export async function deletePanelAddress(name: string){
    if ((window as any).JsInterface) {
        (window as any).JsInterface.deletePanelAddress(name);
    } else if ((window as any).webkit && (window as any).webkit.messageHandlers) {
        (window as any).webkit.messageHandlers.deletePanelAddress.postMessage({ name });
    }
}

export function isWebViewFunc(){
  if((window as any).JsInterface !== undefined && (window as any).JsInterface.getPanelAddresses !== undefined) {
    return true;
  }else if((window as any).webkit && (window as any).webkit.messageHandlers && (window as any).webkit.messageHandlers.getPanelAddresses !== undefined) {
    return true;
  }else {
    return false;
  }
}

export function panelApiBase(address: string): string {
  if (typeof address !== 'string' || !/^https?:\/\//i.test(address) || /[\s\\?#]/.test(address)) return '';
  try {
    const url = new URL(address);
    const local = ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
    if (url.username || url.password || url.port === '0' || (url.protocol !== 'https:' && !local)) return '';
    return url.href.replace(/\/+$/, '') + '/api/v1/';
  } catch {
    return '';
  }
}
