package com.example.fixchain.gateway;

import quickfix.SessionID;

/** Session identities; these MUST match the SenderCompID/TargetCompID in the .cfg files. */
public final class GatewaySessions {

    public static final SessionID CLIENT = new SessionID("FIX.4.4", "GATEWAY", "CLIENT");
    public static final SessionID ROUTER = new SessionID("FIX.4.4", "GATEWAY", "ROUTER");

    private GatewaySessions() {
    }
}
