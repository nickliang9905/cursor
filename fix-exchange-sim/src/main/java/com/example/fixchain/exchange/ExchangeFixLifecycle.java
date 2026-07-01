package com.example.fixchain.exchange;

import com.example.fixchain.common.fix.FixEngineFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import quickfix.Acceptor;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.InputStream;

@Component
public class ExchangeFixLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ExchangeFixLifecycle.class);

    private final ExchangeFixApplication application;
    private Acceptor acceptor;

    public ExchangeFixLifecycle(ExchangeFixApplication application) {
        this.application = application;
    }

    @PostConstruct
    public void start() throws Exception {
        try (InputStream acc = new ClassPathResource("quickfixj-acceptor.cfg").getInputStream()) {
            acceptor = FixEngineFactory.acceptor(acc, application);
            acceptor.start();
        }
        log.info("Exchange simulator started (acceptor for ROUTER)");
    }

    @PreDestroy
    public void stop() {
        if (acceptor != null) {
            acceptor.stop();
        }
        log.info("Exchange simulator stopped");
    }
}
