package com.basira.biz.web;

import com.basira.biz.client.DataClient;
import com.basira.biz.domain.BizErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.web.ApiResponse;
import com.basira.sdk.web.GlobalExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 数据/知识服务拒绝请求（4xx）时，转换为本服务的错误码返回给工作台，并附上下游的错误码。 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DownstreamErrors {

    private final GlobalExceptionHandler delegate;

    public DownstreamErrors(GlobalExceptionHandler delegate) {
        this.delegate = delegate;
    }

    @ExceptionHandler(DataClient.Rejected.class)
    public ResponseEntity<ApiResponse<Void>> rejected(DataClient.Rejected e, HttpServletRequest req) {
        var code = switch (e.status()) {
            case 403 -> SdkErrors.PERMISSION_DENIED;
            case 404 -> BizErrors.NOT_FOUND;
            case 409 -> BizErrors.VERSION_CONFLICT;
            default -> BizErrors.BAD_REQUEST;
        };
        return delegate.basira(new BasiraException(code, Map.of("downstream_code", e.code())), req);
    }
}
