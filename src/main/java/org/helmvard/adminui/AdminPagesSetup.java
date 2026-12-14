package org.helmvard.adminui;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Setup-Assistent beim ersten Start: Netzwerk, Hauptkonto, eigenes Konto, erster Spielserver.
 * Nur mit dem geheimen Einmal-Link erreichbar, danach gesperrt.
 */
public final class AdminPagesSetup {

    private AdminPagesSetup() {}

    private static String shell(Lang l, String title, String inner) {
        String body = """
            <main class="setup">
              <div class="setup-brand">%s<span class="brand-text"><span class="brand-name">Helmvard</span><span class="brand-sub">%s</span></span>
                <div class="lang lang-inline" role="group" aria-label="%s">
                  <a href="/admin/lang?set=de&amp;back=/setup" class="%s" hreflang="de">DE</a>
                  <a href="/admin/lang?set=en&amp;back=/setup" class="%s" hreflang="en">EN</a>
                </div>
              </div>
              %s
            </main>
            """.formatted(AdminIcons.mark(), esc(t(l, "Einrichtung", "Setup")), esc(t(l, "Sprache", "Language")),
                l == Lang.DE ? "on" : "", l == Lang.EN ? "on" : "", inner);
        return document(l, title + " · Helmvard", "is-setup", body);
    }

    /** Hinweis, wenn jemand ohne gültigen Link kommt oder das Panel vor der Einrichtung öffnet. */
    public static String pending(Lang l, boolean badLink) {
        return shell(l, t(l, "Einrichtung", "Setup"), """
            <section class="setup-card">
              <h1>%s</h1>
              <p>%s</p>
              <pre class="setup-code">./start.sh setup-link</pre>
            </section>
            """.formatted(
                esc(badLink ? t(l, "Dieser Einrichtungslink ist ungültig", "This setup link is not valid")
                        : t(l, "Helmvard ist noch nicht eingerichtet", "Helmvard is not set up yet")),
                esc(t(l, "Öffne den geheimen Einrichtungslink, den start.sh bei der Installation angezeigt hat. Du kannst ihn auf dem Server jederzeit erneut anzeigen:",
                        "Open the secret setup link that start.sh showed during installation. You can show it again on the server at any time:"))));
    }

    public static String wizard(Lang l, String token, String error, String serverName, String prefix) {
        String steps = """
            <ol class="setup-steps" data-wizard-progress>
              <li class="on">%s</li><li>%s</li><li>%s</li><li>%s</li><li>%s</li>
            </ol>
            """.formatted(esc(t(l, "Netzwerk", "Network")), esc(t(l, "Hauptkonto", "Main account")), esc(t(l, "Dein Konto", "Your account")),
                esc(t(l, "Spielserver", "Game server")), esc(t(l, "Fertig", "Done")));

        String s1 = step(1, t(l, "Willkommen bei Helmvard", "Welcome to Helmvard"),
                t(l, "In vier Schritten ist eure Leitstelle bereit. Alles lässt sich später im Panel ändern.",
                        "Your control room is ready in four steps. Everything can be changed later in the panel."),
                field(t(l, "Netzwerkname", "Network name"), "<input class=\"input\" name=\"serverName\" maxlength=\"64\" required value=\"" + esc(serverName)
                        + "\" data-summary=\"name\" autofocus>", t(l, "Steht in der Seitenleiste und in 2FA-Apps", "Shown in the sidebar and 2FA apps"))
                        + field(t(l, "Präfix für Nachrichten im Spiel", "Prefix for in-game messages"), "<input class=\"input mono\" name=\"broadcastPrefix\" maxlength=\"128\" value=\""
                        + esc(prefix) + "\" data-prefix-input>", t(l, "Farbcodes mit § oder &", "Colour codes with § or &"))
                        + "<div class=\"mc-chat\" data-prefix-preview>" + McText.toHtml(prefix) + "<span class=\"mc-f\">"
                        + esc(t(l, "Willkommen auf dem Server!", "Welcome to the server!")) + "</span></div>");

        String s2 = step(2, t(l, "Hauptkonto „root“", "Main account “root”"),
                t(l, "root ist das geschützte Notfallkonto mit allen Rechten. Es lässt sich nicht löschen oder sperren. Nutze es selten und bewahre das Passwort sicher auf.",
                        "root is the protected emergency account with every permission. It cannot be deleted or disabled. Use it rarely and keep the password safe."),
                field(t(l, "Passwort für root", "Password for root"), "<input class=\"input\" type=\"password\" name=\"rootPassword\" minlength=\"12\" autocomplete=\"new-password\" required>",
                        t(l, "Mindestens 12 Zeichen, am besten ein Satz aus mehreren Wörtern", "At least 12 characters, ideally a phrase of several words"))
                        + field(t(l, "Wiederholen", "Repeat"), "<input class=\"input\" type=\"password\" name=\"rootPassword2\" minlength=\"12\" autocomplete=\"new-password\" required data-match=\"rootPassword\">", null));

        String s3 = step(3, t(l, "Dein persönliches Konto", "Your personal account"),
                t(l, "Für den Alltag empfehlen wir ein eigenes Admin-Konto statt root. Leer lassen, um es später anzulegen.",
                        "For everyday work we recommend your own admin account instead of root. Leave empty to create it later."),
                field(t(l, "Benutzername", "Username"), "<input class=\"input\" name=\"username\" maxlength=\"64\" pattern=\"[A-Za-z0-9._\\-]{3,64}\" autocomplete=\"username\" data-summary=\"user\">", null)
                        + field(t(l, "Anzeigename", "Display name"), "<input class=\"input\" name=\"displayName\" maxlength=\"64\">", t(l, "Optional", "Optional"))
                        + field(t(l, "Passwort", "Password"), "<input class=\"input\" type=\"password\" name=\"password\" minlength=\"12\" autocomplete=\"new-password\" data-required-with=\"username\">", null)
                        + field(t(l, "Wiederholen", "Repeat"), "<input class=\"input\" type=\"password\" name=\"password2\" minlength=\"12\" autocomplete=\"new-password\" data-match=\"password\">", null));

        String s4 = step(4, t(l, "Erster Spielserver", "First game server"),
                t(l, "Jeder Server bekommt einen eigenen Schlüssel und ein eigenes Token für das Helmvard-Plugin. Weitere legst du später unter Server an.",
                        "Every server gets its own key and token for the Helmvard plugin. Add more later under Servers."),
                field(t(l, "Server-Schlüssel", "Server key"), "<input class=\"input mono\" name=\"serverKey\" maxlength=\"64\" pattern=\"[a-z0-9][a-z0-9_\\-]{1,63}\" placeholder=\"lobby\" data-summary=\"server\">",
                        t(l, "Kleinbuchstaben, Ziffern, Strich, z. B. lobby oder citybuild-1. Leer lassen, um ihn später anzulegen.",
                                "Lowercase letters, digits, dash, e.g. lobby or citybuild-1. Leave empty to add it later.")));

        String s5 = step(5, t(l, "Alles bereit", "All set"),
                t(l, "Prüfe kurz die Angaben. Mit „Einrichtung abschließen“ wird Helmvard eingerichtet und dieser Assistent gesperrt.",
                        "Quickly check the details. “Finish setup” sets up Helmvard and locks this assistant."),
                """
                <dl class="facts setup-summary">
                  <div><dt>%s</dt><dd data-summary-out="name">–</dd></div>
                  <div><dt>%s</dt><dd>root</dd></div>
                  <div><dt>%s</dt><dd data-summary-out="user">–</dd></div>
                  <div><dt>%s</dt><dd data-summary-out="server" class="mono">–</dd></div>
                </dl>
                <p class="field-hint">%s</p>
                """.formatted(esc(t(l, "Netzwerk", "Network")), esc(t(l, "Hauptkonto", "Main account")), esc(t(l, "Dein Konto", "Your account")),
                        esc(t(l, "Spielserver", "Game server")),
                        esc(t(l, "Nach dem ersten Login richtest du 2FA ein; sie ist für alle Konten Pflicht.", "After the first sign-in you set up 2FA; it is required for every account."))));

        String inner = """
            <form class="setup-card" method="post" action="/setup" data-wizard novalidate>
              %s
              %s
              <input type="hidden" name="token" value="%s">
              %s%s%s%s%s
              <div class="setup-nav">
                <button class="btn btn-ghost" type="button" data-wizard-back hidden>%s</button>
                <span class="setup-count" data-wizard-count></span>
                <button class="btn btn-primary" type="button" data-wizard-next>%s</button>
                <button class="btn btn-primary" type="submit" data-wizard-finish hidden>%s</button>
              </div>
            </form>
            """.formatted(steps,
                error == null ? "" : "<p class=\"alert\" role=\"alert\">" + esc(error) + "</p>",
                esc(token), s1, s2, s3, s4, s5,
                esc(t(l, "Zurück", "Back")), esc(t(l, "Weiter", "Next")), esc(t(l, "Einrichtung abschließen", "Finish setup")));
        return shell(l, t(l, "Einrichtung", "Setup"), inner);
    }

    private static String step(int n, String title, String lead, String fields) {
        return """
            <section class="setup-step" data-step="%d">
              <h1>%s</h1>
              <p class="setup-lead">%s</p>
              <div class="stack">%s</div>
            </section>
            """.formatted(n, esc(title), esc(lead), fields);
    }

    /** Abschluss: Token des ersten Servers wird genau hier einmal gezeigt, samt fertiger Plugin-Konfiguration. */
    public static String done(Lang l, String baseUrl, String serverKey, String token) {
        String server = serverKey == null ? "" : """
            <div class="setup-block">
              <h2>%s</h2>
              <p>%s</p>
              <pre class="setup-code" data-copy-source>api:
              baseUrl: "%s"
              serverKey: "%s"
              serverToken: "%s"</pre>
              <button class="btn" type="button" data-copy="%s">%s<span>%s</span></button>
            </div>
            """.formatted(esc(t(l, "Plugin verbinden", "Connect the plugin")),
                esc(t(l, "Lege Helmvard.jar in den plugins-Ordner des Servers und trage das in plugins/Helmvard/config.yml ein. Das Token wird nur jetzt angezeigt.",
                        "Put Helmvard.jar into the server's plugins folder and put this into plugins/Helmvard/config.yml. The token is only shown now.")),
                esc(baseUrl), esc(serverKey), esc(token),
                esc("api:\n  baseUrl: \"" + baseUrl + "\"\n  serverKey: \"" + serverKey + "\"\n  serverToken: \"" + token + "\""),
                AdminIcons.copy(), esc(t(l, "Kopieren", "Copy")));
        String inner = """
            <section class="setup-card">
              <div class="setup-done-icon"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 6 9 17l-5-5"/></svg></div>
              <h1>%s</h1>
              <p class="setup-lead">%s</p>
              %s
              <a class="btn btn-primary btn-block" href="/admin/login">%s</a>
            </section>
            """.formatted(esc(t(l, "Helmvard ist eingerichtet", "Helmvard is set up")),
                esc(t(l, "Melde dich jetzt an. Beim ersten Login richtest du 2FA ein, danach führt dich eine kurze Einführung durchs Panel.",
                        "Sign in now. At first sign-in you set up 2FA, then a short tour shows you around.")),
                server, esc(t(l, "Zur Anmeldung", "Go to sign-in")));
        return shell(l, t(l, "Fertig", "Done"), inner);
    }
}
