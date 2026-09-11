package org.webshell.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** 统一错误响应：{"code":..., "message":...} */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class,
            jakarta.validation.ConstraintViolationException.class})
    public ResponseEntity<Map<String, String>> badRequest(Exception e) {
        String msg;
        if (e instanceof MethodArgumentNotValidException mane) {
            msg = mane.getBindingResult().getAllErrors().isEmpty() ? "参数错误" : mane.getBindingResult().getAllErrors().get(0).getDefaultMessage();
        } else {
            msg = e.getMessage();
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("code", "BAD_REQUEST", "message", msg == null ? "参数错误" : msg));
    }

    /**
     * JSON 请求体解析失败（v0.7.1）：cause 链里有 JsonBodyLimitFilter.BodyTooLargeException
     * （chunked 超限在读流时抛出、被 MVC 包成 HttpMessageNotReadableException）→ 413；
     * 其余维持 400「不是合法 JSON」语义。
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> unreadable(
            org.springframework.http.converter.HttpMessageNotReadableException e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof org.webshell.security.JsonBodyLimitFilter.BodyTooLargeException) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                        .body(Map.of("code", "BODY_TOO_LARGE", "message", c.getMessage()));
            }
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("code", "BAD_REQUEST", "message", "请求体不是合法的 JSON（注意使用 UTF-8 编码）"));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, String>> forbidden(SecurityException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("code", "FORBIDDEN", "message", e.getMessage()));
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, String>> apiError(ApiException e) {
        return ResponseEntity.status(e.getStatus())
                .body(Map.of("code", e.getCode(), "message", e.getMessage() == null ? "请求失败" : e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> serverError(Exception e) {
        log.error("未处理异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("code", "INTERNAL_ERROR", "message", "服务内部错误: " + e.getClass().getSimpleName()));
    }
}
