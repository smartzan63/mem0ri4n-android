package org.localmemory.shell;

import java.security.MessageDigest;

/** Binder lifecycle protocol. Memory requests use authenticated localhost MCP. */
final class MemoryLink {
    private MemoryLink() {}
    static final int CONNECT=1, STARTING=2, READY=3, OFFLINE=4;

    static byte[] digest(byte[] key) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(key);
    }
}
