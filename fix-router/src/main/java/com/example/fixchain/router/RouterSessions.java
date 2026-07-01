package com.example.fixchain.router;

import quickfix.SessionID;

/** Session identities; these MUST match the SenderCompID/TargetCompID in the .cfg files. */
public final class RouterSessions {

    public static final SessionID GATEWAY = new SessionID("FIX.4.4", "ROUTER", "GATEWAY");
    public static final SessionID EXCHANGE = new SessionID("FIX.4.4", "ROUTER", "EXCHANGE");

    private RouterSessions() {
    }
}
