package ru.urfu.modeusbot.modeus;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;

import javax.net.ssl.SSLException;

public class ModeusException extends RuntimeException {

    public enum Reason {
        CONFIGURATION, TOKEN_EXPIRED, SIGN_IN_FAILED, ACCESS_DENIED,
        TIMEOUT, NETWORK, SERVER_ERROR, INVALID_RESPONSE
    }

    private final Reason reason;

    public ModeusException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    public static ModeusException httpFailure(String operation, int status) {
        Reason reason = switch (status) {
            case 401 -> Reason.SIGN_IN_FAILED;
            case 403 -> Reason.ACCESS_DENIED;
            case 408, 504 -> Reason.TIMEOUT;
            case 429 -> Reason.SERVER_ERROR;
            default -> status >= 500 ? Reason.SERVER_ERROR : Reason.INVALID_RESPONSE;
        };
        return new ModeusException(reason, operation + " — HTTP " + status + ".");
    }

    public static ModeusException networkFailure(String operation, Throwable failure) {
        Throwable cause = failure;
        boolean connectionFailure = false;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return new ModeusException(Reason.TIMEOUT, operation + ". Превышено время ожидания.");
            }
            if (cause instanceof SSLException) {
                return new ModeusException(Reason.NETWORK, operation + ". Не удалось установить TLS-соединение.");
            }
            if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
                return new ModeusException(Reason.NETWORK, operation + ". Не удалось определить адрес сервера.");
            }
            connectionFailure |= cause instanceof ConnectException;
        }
        String detail = connectionFailure ? "Не удалось соединиться с сервером." : "Ошибка ввода-вывода.";
        return new ModeusException(Reason.NETWORK, operation + ". " + detail);
    }
}
