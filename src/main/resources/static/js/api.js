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
    if (res.status === 401 && data && data.code === 'UNAUTHENTICATED') {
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
