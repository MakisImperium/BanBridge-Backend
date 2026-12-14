package org.helmvard.adminui;

import org.helmvard.repo.UsersRepository.TeamMember;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Teamchat: nur das Gerüst. Inhalte entstehen in assets/chat.js, weil nur der Browser entschlüsseln kann.
 */
public final class AdminPagesChat {

    private AdminPagesChat() {}

    public static String page(PageCtx ctx, TeamMember me) {
        String body = """
            <div class="chat-app" data-chat data-me="%s" data-me-label="%s">
              <aside class="chat-side">
                <div class="chat-side-head">
                  <h2>%s</h2>
                  <div class="row">
                    <button class="icon-btn" type="button" data-chat-new-dm title="%s" aria-label="%s">%s</button>
                    <button class="icon-btn" type="button" data-chat-new-channel title="%s" aria-label="%s" hidden>#</button>
                  </div>
                </div>
                <label class="search chat-search">%s<input class="input" type="search" placeholder="%s" aria-label="%s" data-chat-search></label>
                <nav class="chat-list" data-chat-list aria-label="%s"></nav>
              </aside>
              <section class="chat-main" aria-live="polite">
                <header class="chat-head" data-chat-head></header>
                <div class="chat-messages" data-chat-messages role="log"></div>
                <form class="chat-compose" data-chat-compose hidden>
                  <textarea class="input" rows="1" maxlength="4000" placeholder="%s" aria-label="%s" data-chat-input></textarea>
                  <button class="btn btn-primary" type="submit">%s<span>%s</span></button>
                </form>
              </section>
              <aside class="chat-members" data-chat-members hidden></aside>
              <div class="chat-lock" data-chat-lock hidden></div>
            </div>
            <script src="/admin/assets/chat.js?v=%s" defer></script>
            """.formatted(
                esc(me.username()), esc(me.label()),
                esc(ctx.t("Chats", "Chats")),
                esc(ctx.t("Neue Direktnachricht", "New direct message")), esc(ctx.t("Neue Direktnachricht", "New direct message")), AdminIcons.message(),
                esc(ctx.t("Neuer Kanal", "New channel")), esc(ctx.t("Neuer Kanal", "New channel")),
                AdminIcons.search(), esc(ctx.t("Chats durchsuchen", "Search chats")), esc(ctx.t("Chats durchsuchen", "Search chats")),
                esc(ctx.t("Chats", "Chats")),
                esc(ctx.t("Nachricht schreiben, Enter sendet, Umschalt+Enter für neue Zeile", "Write a message, Enter sends, Shift+Enter for a new line")),
                esc(ctx.t("Nachricht", "Message")),
                AdminIcons.send(), esc(ctx.t("Senden", "Send")),
                ASSET_VERSION);
        String sub = "<span class=\"e2e\">" + lockIcon() + esc(ctx.t("Ende-zu-Ende verschlüsselt: nur Mitglieder lesen mit, der Server nicht",
                "End-to-end encrypted: only members can read, not the server")) + "</span>";
        return Layout.page(ctx, "chat", ctx.t("Teamchat", "Team chat"), sub, "", body);
    }

    static String lockIcon() {
        return "<svg class=\"i\" viewBox=\"0 0 24 24\" aria-hidden=\"true\"><rect width=\"18\" height=\"11\" x=\"3\" y=\"11\" rx=\"2\"/><path d=\"M7 11V7a5 5 0 0 1 10 0v4\"/></svg>";
    }
}
