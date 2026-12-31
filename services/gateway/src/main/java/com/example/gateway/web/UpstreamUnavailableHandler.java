package com.example.gateway.web;

import io.netty.channel.ConnectTimeoutException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;

/**
 * An upstream service that cannot be reached (stopped, restarting, unresolvable or timing out)
 * is an unavailable dependency: answer with the contract's 503 DEPENDENCY_UNAVAILABLE problem
 * instead of the default 500, without revealing upstream addresses. Runs before Spring Boot's
 * default handler (order -1); every other error is left to it.
 */
@Component
@Order(-2)
public class UpstreamUnavailableHandler implements WebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(UpstreamUnavailableHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        if (!isUnavailable(error)) {
            return Mono.error(error);
        }
        log.warn("Upstream unavailable for {} {}: {}", exchange.getRequest().getMethod(),
                exchange.getRequest().getPath().value(), error.getClass().getSimpleName());
        return Problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE",
                "A required service is temporarily unavailable. Try again shortly.");
    }

    static boolean isUnavailable(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ConnectException || t instanceof ConnectTimeoutException
                    || t instanceof UnknownHostException || t instanceof TimeoutException
                    || t instanceof PrematureCloseException) {
                return true;
            }
        }
        return false;
    }
}
