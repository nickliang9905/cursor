package com.example.fixchain.common.fix;

import quickfix.Acceptor;
import quickfix.Application;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.Initiator;
import quickfix.LogFactory;
import quickfix.MemoryStoreFactory;
import quickfix.MessageFactory;
import quickfix.MessageStoreFactory;
import quickfix.SLF4JLogFactory;
import quickfix.SessionSettings;
import quickfix.SocketAcceptor;
import quickfix.SocketInitiator;

import java.io.InputStream;

/**
 * Builds QuickFIX/J acceptors and initiators from a config stream. Uses an in-memory message
 * store to keep the demo self-contained; a production deployment would swap in a
 * {@code JdbcStoreFactory} (or file store) so sequence numbers and resends survive restarts.
 */
public final class FixEngineFactory {

    private FixEngineFactory() {
    }

    public static Acceptor acceptor(InputStream config, Application application) throws ConfigError {
        SessionSettings settings = new SessionSettings(config);
        MessageStoreFactory storeFactory = new MemoryStoreFactory();
        LogFactory logFactory = new SLF4JLogFactory(settings);
        MessageFactory messageFactory = new DefaultMessageFactory();
        return new SocketAcceptor(application, storeFactory, settings, logFactory, messageFactory);
    }

    public static Initiator initiator(InputStream config, Application application) throws ConfigError {
        SessionSettings settings = new SessionSettings(config);
        MessageStoreFactory storeFactory = new MemoryStoreFactory();
        LogFactory logFactory = new SLF4JLogFactory(settings);
        MessageFactory messageFactory = new DefaultMessageFactory();
        return new SocketInitiator(application, storeFactory, settings, logFactory, messageFactory);
    }
}
