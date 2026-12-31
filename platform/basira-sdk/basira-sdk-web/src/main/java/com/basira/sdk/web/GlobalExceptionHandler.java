package com.basira.sdk.web;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.ErrorCategory;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.core.error.SdkErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 把异常转换为统一响应，文本按请求头 {@code Accept-Language} 选择中文、英文或阿拉伯文。系统错误的详情只写日志，不返回客户端。 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BasiraException.class)
    public ResponseEntity<ApiResponse<Void>> basira(BasiraException e, HttpServletRequest req) {
        if (e.errorCode().category() == ErrorCategory.SYS) {
            log.error("System error {} details={}", e.errorCode().code(), e.details(), e);
            return body(SdkErrors.INTERNAL, req);
        }
        log.info("Business error {} {} details={}", e.errorCode().code(), e.getMessage(), e.details());
        return body(e.errorCode().code(), e.localizedMessage(language(req)), e.errorCode().httpStatus());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> invalid(MethodArgumentNotValidException e, HttpServletRequest req) {
        // 字段校验文本由 Bean Validation 按请求语言生成（Spring 从 Accept-Language 设置语言）
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage()).findFirst()
                .orElse(ErrorMessages.shared().message(SdkErrors.VALIDATION, language(req)));
        return body(SdkErrors.VALIDATION.code(), msg, 400);
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> conflict(OptimisticLockingFailureException e, HttpServletRequest req) {
        return body(SdkErrors.VERSION_CONFLICT, req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> unknown(Exception e, HttpServletRequest req) {
        // 嵌套在框架异常中的业务异常（如 MyBatis 包装的组织隔离异常）按业务异常处理
        Throwable t = e;
        while (t != null) {
            if (t instanceof BasiraException be) {
                return basira(be, req);
            }
            t = t.getCause();
        }
        // 框架判定的客户端错误（路径不存在、方法不支持、请求体无法解析、参数类型不对等）保留 4xx，不当作系统错误
        int status = clientStatus(e);
        if (status > 0) {
            ErrorCode code = status == 404 ? SdkErrors.NOT_FOUND : SdkErrors.VALIDATION;
            log.info("Client error {} {} {}: {}", status, req.getMethod(), req.getRequestURI(), e.toString());
            return body(code.code(), ErrorMessages.shared().message(code, language(req)), status);
        }
        log.error("Unhandled error", e);
        return body(SdkErrors.INTERNAL, req);
    }

    private static int clientStatus(Exception e) {
        if (e instanceof org.springframework.web.ErrorResponse er && er.getStatusCode().is4xxClientError()) {
            return er.getStatusCode().value();
        }
        if (e instanceof org.springframework.http.converter.HttpMessageNotReadableException
                || e instanceof org.springframework.beans.TypeMismatchException) {
            return 400;
        }
        return 0;
    }

    /** 请求的界面语言：{@code zh}、{@code en} 或 {@code ar}。 */
    public static String language(HttpServletRequest req) {
        return ErrorMessages.resolveLanguage(req == null ? null : req.getHeader("Accept-Language"));
    }

    private static ResponseEntity<ApiResponse<Void>> body(ErrorCode code, HttpServletRequest req) {
        return body(code.code(), ErrorMessages.shared().message(code, language(req)), code.httpStatus());
    }

    private static ResponseEntity<ApiResponse<Void>> body(String code, String message, int status) {
        String trace = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        return ResponseEntity.status(status).body(new ApiResponse<>(code, message, null, trace));
    }
}
