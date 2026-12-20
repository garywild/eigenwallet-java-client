package eigenwallet.client;

import java.awt.GraphicsEnvironment;
import java.io.Console;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * Gets the ASB RPC password without it ever being written in your code.
 *
 * <p>Looks in this order:
 * <ol>
 *   <li>{@code ASB_RPC_PASSWORD_FILE}: path of a file holding the password (for example a Docker secret, or a file
 *       inside the vault). A trailing newline is ignored.</li>
 *   <li>{@code ASB_RPC_PASSWORD}: the password itself (for example set with {@code read -s} in a terminal).</li>
 *   <li>A password dialog, when there is a screen (Eclipse, desktop).</li>
 *   <li>A hidden prompt in the terminal, when there is one.</li>
 * </ol>
 * Without any of these (a headless service with no secret configured) it fails with a clear message instead of
 * hanging.
 *
 * <p>{@link #connect(URI)} also checks the password against the ASB and, when it was typed, lets you try again.
 */
public final class RpcPassword {

    public static final String ENV_FILE = "ASB_RPC_PASSWORD_FILE";
    public static final String ENV = "ASB_RPC_PASSWORD";

    /** Where the password came from. */
    public enum Source { FILE, ENVIRONMENT, DIALOG, CONSOLE }

    /** A password and where it came from. Its {@link #toString()} does not reveal the password. */
    public record Obtained(String password, Source source) {
        public boolean typed() {
            return source == Source.DIALOG || source == Source.CONSOLE;
        }

        @Override
        public String toString() {
            return "Obtained[password=*****, source=" + source + "]";
        }
    }

    private static final int ATTEMPTS = 3;

    private RpcPassword() {
    }

    /** The password, from the first source that has one (see the class description). */
    public static String get() {
        return obtain(System.getenv(), null).password();
    }

    /**
     * Connects to the ASB and checks the password. A typed password that is refused may be tried again (3 attempts
     * in total); a password from a file or the environment that is refused fails at once.
     */
    public static AsbRpcClient connect(URI endpoint) {
        return connect(endpoint, System.getenv());
    }

    static AsbRpcClient connect(URI endpoint, Map<String, String> env) {
        String note = null;
        for (int attempt = 1; ; attempt++) {
            Obtained pw = obtain(env, note);
            AsbRpcClient rpc = new AsbRpcClient(endpoint, pw.password());
            try {
                rpc.checkConnection();
                return rpc;
            } catch (EigenwalletException e) {
                if (e.getReason() != EigenwalletException.Reason.UNAUTHORIZED) {
                    throw e;
                }
                if (!pw.typed()) {
                    throw new EigenwalletException("The ASB refused the password from " + describe(pw.source())
                            + ". Use the RPC password from gen-rpc-auth.", EigenwalletException.Reason.UNAUTHORIZED,
                            null, e);
                }
                if (attempt >= ATTEMPTS) {
                    throw new EigenwalletException("Wrong RPC password " + ATTEMPTS + " times; giving up.",
                            EigenwalletException.Reason.UNAUTHORIZED, null, e);
                }
                note = "Wrong password (this is the RPC password from gen-rpc-auth, not the vault password). "
                        + "Try again:";
            }
        }
    }

    static Obtained obtain(Map<String, String> env, String note) {
        if (note == null) {
            String file = env.get(ENV_FILE);
            if (file != null && !file.isBlank()) {
                return new Obtained(readFile(Path.of(file)), Source.FILE);
            }
            String direct = env.get(ENV);
            if (direct != null && !direct.isEmpty()) {
                return new Obtained(direct, Source.ENVIRONMENT);
            }
        }
        if (!GraphicsEnvironment.isHeadless()) {
            String typed = dialog(note);
            if (typed == null) {
                throw new EigenwalletException("No RPC password entered (dialog cancelled)");
            }
            return new Obtained(typed, Source.DIALOG);
        }
        Console console = System.console();
        if (console != null) {
            if (note != null) {
                console.printf("%s%n", note);
            }
            char[] pw = console.readPassword("ASB RPC password: ");
            if (pw == null) {
                throw new EigenwalletException("No RPC password entered");
            }
            String s = new String(pw);
            Arrays.fill(pw, '\0');
            return new Obtained(s, Source.CONSOLE);
        }
        throw new EigenwalletException("No ASB RPC password: set " + ENV_FILE + " (a file holding the password) or "
                + ENV + ". There is no screen or terminal to ask for it.");
    }

    static String readFile(Path file) {
        try {
            warnIfReadableByOthers(file);
            String s = Files.readString(file, StandardCharsets.UTF_8);
            // strip one trailing line break, keep any other whitespace (it may be part of the password)
            if (s.endsWith("\r\n")) {
                s = s.substring(0, s.length() - 2);
            } else if (s.endsWith("\n")) {
                s = s.substring(0, s.length() - 1);
            }
            if (s.isEmpty()) {
                throw new EigenwalletException("RPC password file " + file + " is empty");
            }
            return s;
        } catch (IOException e) {
            throw new EigenwalletException("Cannot read RPC password file " + file + " (" + ENV_FILE + "): "
                    + e.getMessage(), e);
        }
    }

    private static void warnIfReadableByOthers(Path file) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
            if (perms.contains(PosixFilePermission.GROUP_READ) || perms.contains(PosixFilePermission.OTHERS_READ)) {
                System.getLogger(RpcPassword.class.getName()).log(System.Logger.Level.WARNING,
                        "RPC password file " + file + " is readable by other users; run: chmod 600 " + file);
            }
        } catch (UnsupportedOperationException | IOException e) {
            // not a POSIX file system, or no access to the attributes: nothing to check
        }
    }

    private static String dialog(String note) {
        javax.swing.JPasswordField field = new javax.swing.JPasswordField(30);
        Object message = note == null ? field : new Object[] {note, field};
        // ask for focus on the field once the dialog shows
        field.addAncestorListener(new javax.swing.event.AncestorListener() {
            @Override
            public void ancestorAdded(javax.swing.event.AncestorEvent e) {
                field.requestFocusInWindow();
            }

            @Override
            public void ancestorRemoved(javax.swing.event.AncestorEvent e) {
            }

            @Override
            public void ancestorMoved(javax.swing.event.AncestorEvent e) {
            }
        });
        int ok = javax.swing.JOptionPane.showConfirmDialog(null, message, "ASB RPC password",
                javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE);
        if (ok != javax.swing.JOptionPane.OK_OPTION) {
            return null;
        }
        char[] pw = field.getPassword();
        String s = new String(pw);
        Arrays.fill(pw, '\0');
        return s.isEmpty() ? null : s;
    }

    private static String describe(Source source) {
        return switch (source) {
            case FILE -> ENV_FILE;
            case ENVIRONMENT -> ENV;
            case DIALOG -> "the dialog";
            case CONSOLE -> "the terminal";
        };
    }
}
