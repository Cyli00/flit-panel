package com.admin.common.exception;

import com.admin.common.lang.R;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public R validation(MethodArgumentNotValidException e) {
        String reason = e.getBindingResult().getAllErrors().stream()
                .filter(error -> !(error instanceof FieldError field && field.isBindingFailure()))
                .map(ObjectError::getDefaultMessage)
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse("请求参数无效");
        return R.err(500, reason);
    }

    @ExceptionHandler(UnauthorizedException.class)
    public R unauthorized(UnauthorizedException e) {
        return R.err(401, e.getMessage());
    }

    @ExceptionHandler(RequestRejectedException.class)
    public R rejected(RequestRejectedException e) {
        return R.err(-2, e.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, NumberFormatException.class})
    public R malformed() {
        return R.err(-2, "请求参数无效");
    }

    @ExceptionHandler(Exception.class)
    public R unexpected(Exception e) throws Exception {
        if (e instanceof ErrorResponse) throw e;
        String location = java.util.Arrays.stream(e.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("com.admin."))
                .findFirst().map(StackTraceElement::toString).orElse("framework");
        log.error("处理请求失败，异常类型 {}，位置 {}", e.getClass().getName(), location);
        return R.err(-2, "请求未完成，请稍后重试");
    }
}
