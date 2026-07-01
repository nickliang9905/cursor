package com.example.fixchain.gateway;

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

/** Starts the client-facing acceptor and the router-facing initiator on application startup. */
@Component
public class GatewayFixLifecycle {

    private static final Logger log = LoggerFactory.getLogger(GatewayFixLifecycle.class);

    private final GatewayFixApplication application;
    private Acceptor acceptor;
    private Initiator initiator;

    public GatewayFixLifecycle(GatewayFixApplication application) {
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
        log.info("Gateway FIX engines started (acceptor for CLIENT, initiator to ROUTER)");
    }

    @PreDestroy
    public void stop() {
        if (initiator != null) {
            initiator.stop();
        }
        if (acceptor != null) {
            acceptor.stop();
        }
        log.info("Gateway FIX engines stopped");
    }
}
