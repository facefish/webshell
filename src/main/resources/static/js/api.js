// API 封装：同源 Session Cookie + X-XSRF-TOKEN 头（S8）
function csrfToken() {
  const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
  return m ? decodeURIComponent(m[1]) : '';
}

export class ApiError extends Error {
  constructor(status, code, message) {
    super(message || '请求失败');
    this.status = status;
    this.code = code;
  }
}

// v0.6.8：仅按状态码判定 401（原先还要求响应体是 JSON 且 code===UNAUTHENTICATED——
// 反代/网关返回 HTML 401 页时不派发事件，SPA 停在"看似登录"的死界面）。
// 登录两端点除外：密码错误也是 401，派发会重置 TOTP 二步表单。
function unauthorized(path, res) {
  if (res.status !== 401) return false;
  return path !== '/api/login' && path !== '/api/login/totp';
}

async function request(method, path, body) {
  const opts = { method, headers: {} };
  if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  if (method !== 'GET') opts.headers['X-XSRF-TOKEN'] = csrfToken();
  const res = await fetch(path, opts);
  let data = {};
  try { data = await res.json(); } catch { /* 空响应 */ }
  if (!res.ok) {
    if (unauthorized(path, res)) {
      window.dispatchEvent(new CustomEvent('app:unauthorized'));
    }
    throw new ApiError(res.status, (data && data.code) || '', (data && data.message) || `HTTP ${res.status}`);
  }
  return data;
}

export const get = (path) => request('GET', path);
export const post = (path, body) => request('POST', path, body ?? {});
export const put = (path, body) => request('PUT', path, body);
export const del = (path) => request('DELETE', path);

// 文件上传（F7.2）：multipart，浏览器自动设置 Content-Type 边界，不手动指定
export async function upload(path, formData) {
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'X-XSRF-TOKEN': csrfToken() },
    body: formData,
  });
  let data = {};
  try { data = await res.json(); } catch { /* 空响应 */ }
  if (!res.ok) {
    if (unauthorized(path, res)) {
      window.dispatchEvent(new CustomEvent('app:unauthorized'));
    }
    throw new ApiError(res.status, (data && data.code) || '', (data && data.message) || `HTTP ${res.status}`);
  }
  return data;
}
