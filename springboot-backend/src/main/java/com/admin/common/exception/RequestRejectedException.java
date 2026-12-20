package com.admin.common.exception;

public final class RequestRejectedException extends RuntimeException {
    public RequestRejectedException(String reason) {
        super(reason);
    }
}
