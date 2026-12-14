package org.backendbridge;

/**
 * Gibt den PBKDF2-Hash eines Passworts aus, z. B. für {@code admin.rootPasswordHash}.
 * Aufruf: {@code java -cp BackendBridge.jar org.backendbridge.PrintPasswordHash <passwort>}
 */
public final class PrintPasswordHash {
    public static void main(String[] args) {
        if (args.length != 1 || args[0].isBlank()) {
            System.err.println("Usage: PrintPasswordHash <password>");
            System.exit(2);
        }
        System.out.println(PasswordUtil.hashPbkdf2(args[0]));
    }
}
