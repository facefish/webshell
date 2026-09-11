package org.webshell.web;

import org.springframework.http.HttpStatus;

/** 携带状态码与业务错误码的 API 异常（如 SFTP 的 NOT_FOUND / TOO_LARGE / SSH 错误）。 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
}
