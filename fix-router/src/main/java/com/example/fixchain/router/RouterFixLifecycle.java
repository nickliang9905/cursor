package com.example.fixchain.router;

import com.example.fixchain.common.fix.FixEngineFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import quickfix.Acceptor;
import quickfix.Initiator;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.InputStream;

/** Starts the gateway-facing acceptor and the exchange-facing initiator on startup. */
@Component
public class RouterFixLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RouterFixLifecycle.class);

    private final RouterFixApplication application;
    private Acceptor acceptor;
    private Initiator initiator;

    public RouterFixLifecycle(RouterFixApplication application) {
        this.application = application;
    }

    @PostConstruct
    public void start() throws Exception {
        try (InputStream acc = new ClassPathResource("quickfixj-acceptor.cfg").getInputStream()) {
            acceptor = FixEngineFactory.acceptor(acc, application);
            acceptor.start();
        }
        try (InputStream init = new ClassPathResource("quickfixj-initiator.cfg").getInputStream()) {
            initiator = FixEngineFactory.initiator(init, application);
            initiator.start();
        }
        log.info("Router FIX engines started (acceptor for GATEWAY, initiator to EXCHANGE)");
    }

    @PreDestroy
    public void stop() {
        if (initiator != null) {
            initiator.stop();
        }
        if (acceptor != null) {
            acceptor.stop();
        }
        log.info("Router FIX engines stopped");
    }
}
