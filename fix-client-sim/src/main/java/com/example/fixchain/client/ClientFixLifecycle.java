package com.example.fixchain.client;

import com.example.fixchain.common.fix.FixEngineFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import quickfix.Initiator;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.InputStream;

@Component
public class ClientFixLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ClientFixLifecycle.class);

    private final ClientFixApplication application;
    private Initiator initiator;

    public ClientFixLifecycle(ClientFixApplication application) {
        this.application = application;
    }

    @PostConstruct
    public void start() throws Exception {
        try (InputStream init = new ClassPathResource("quickfixj-initiator.cfg").getInputStream()) {
            initiator = FixEngineFactory.initiator(init, application);
            initiator.start();
        }
        log.info("Client FIX initiator started (connecting to GATEWAY)");
    }

    @PreDestroy
    public void stop() {
        if (initiator != null) {
            initiator.stop();
        }
    }
}
