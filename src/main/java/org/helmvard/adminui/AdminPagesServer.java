package org.helmvard.adminui;

import org.helmvard.repo.ServerControlRepository;
import org.helmvard.repo.ServerControlRepository.CommandInfo;
import org.helmvard.repo.ServerControlRepository.Controls;
import org.helmvard.repo.ServerControlRepository.Inventory;
import org.helmvard.repo.ServerControlRepository.PluginInfo;

import java.util.List;
import java.util.Locale;

import static org.helmvard.adminui.AdminUiUtil.*;
import static org.helmvard.adminui.Layout.*;

/**
 * Detailseite eines Spielservers: geladene Plugins, ihre Befehle, Überschreibungen und Konflikte,
 * dazu Deaktivieren und Sperren (Recht servers.plugins).
 */
public final class AdminPagesServer {

    private AdminPagesServer() {}

    public static String detail(PageCtx ctx, String key, Inventory inv, Controls controls) {
        String back = "<a class=\"btn btn-ghost\" href=\"/admin/servers\">" + AdminIcons.back() + "<span>"
                + esc(ctx.t("Alle Server", "All servers")) + "</span></a>";
        boolean canControl = ctx.can("servers.plugins");

        if (inv == null) {
            String body = card(null, null, empty(ctx.t(
                    "Dieser Server hat noch nichts gemeldet. Plugins und Befehle erscheinen, sobald das aktuelle Helmvard-Plugin dort läuft.",
                    "This server has not reported anything yet. Plugins and commands appear once the current Helmvard plugin runs there.")));
            return page(ctx, "servers", key, "", back, body + blockedCard(ctx, key, controls, canControl));
        }

        int cmdCount = 0, overrides = 0, conflicts = 0, active = 0;
        StringBuilder notes = new StringBuilder();
        for (PluginInfo p : inv.plugins()) {
            if (p.enabled()) active++;
            for (CommandInfo c : p.commands()) {
                cmdCount++;
                for (String o : c.overrides()) {
                    overrides++;
                    notes.append("<li><b>").append(esc(p.name())).append("</b> ").append(esc(ctx.t("überschreibt den Standardbefehl ", "overrides the default command ")))
                            .append("<span class=\"mono\">/").append(esc(o)).append("</span></li>");
                }
                if (c.shadowedBy() != null) {
                    conflicts++;
                    notes.append("<li><span class=\"mono\">/").append(esc(c.name())).append("</span> ").append(esc(ctx.t("von ", "from "))).append("<b>")
                            .append(esc(p.name())).append("</b> ").append(esc(ctx.t("ist verdeckt durch ", "is shadowed by "))).append("<b>")
                            .append(esc(c.shadowedBy())).append("</b></li>");
                }
            }
        }

        Lang l = ctx.lang();
        String stats = "<div class=\"stats\">"
                + stat(ctx.t("Plugins aktiv", "Plugins active"), esc(num(l, active)) + "<span class=\"of\"> / " + esc(num(l, inv.plugins().size())) + "</span>", null, null, true)
                + stat(ctx.t("Befehle", "Commands"), esc(num(l, cmdCount)), null, null, false)
                + stat(ctx.t("Überschreibungen", "Overrides"), esc(num(l, overrides)), null,
                esc(conflicts + ctx.t(" verdeckte Befehle", " shadowed commands")), false)
                + stat(ctx.t("Im Panel gesperrt", "Blocked in panel"), esc(num(l, controls.blockedCommands().size() + controls.disabledPlugins().size())), null,
                esc(ctx.t("Plugins und Befehle", "plugins and commands")), false)
                + "</div>";

        String noteCard = notes.isEmpty() ? "" : card(ctx.t("Überschreibungen und Konflikte", "Overrides and conflicts"),
                esc(ctx.t("Hier ersetzt ein Plugin einen anderen Befehl", "A plugin replaces another command here")),
                "<ul class=\"plain notes\">" + notes + "</ul>", "card-key");

        StringBuilder pluginRows = new StringBuilder();
        StringBuilder commandRows = new StringBuilder();
        for (PluginInfo p : inv.plugins()) {
            boolean self = ServerControlRepository.SELF.contains(String.valueOf(p.name()).toLowerCase(Locale.ROOT));
            boolean panelOff = controls.disabledPlugins().contains(p.name());
            String status = panelOff ? "<span class=\"tag tag-warn\">" + esc(ctx.t("Im Panel deaktiviert", "Disabled in panel")) + "</span>"
                    : p.enabled() ? "<span class=\"status\">" + dot("on") + esc(ctx.t("Aktiv", "Active")) + "</span>"
                    : "<span class=\"status\">" + dot("off") + "<span class=\"muted\">" + esc(ctx.t("Aus", "Off")) + "</span></span>";
            StringBuilder chips = new StringBuilder();
            for (CommandInfo c : p.commands()) chips.append("<span class=\"chip mono\">/").append(esc(c.name())).append("</span>");
            String action = "";
            if (canControl && !self) {
                action = toggleForm("/admin/servers/plugin", key, "plugin", p.name(), panelOff ? "enable" : "disable",
                        panelOff ? ctx.t("Aktivieren", "Enable") : ctx.t("Deaktivieren", "Disable"),
                        panelOff ? null : ctx.t("Plugin " + p.name() + " auf " + key + " deaktivieren? Seine Funktionen fallen sofort weg.",
                                "Disable plugin " + p.name() + " on " + key + "? Its features stop right away."), !panelOff);
            }
            pluginRows.append("<tr><td><span class=\"who\"><span><span class=\"who-name\">").append(esc(p.name())).append("</span>")
                    .append("<span class=\"who-id mono\">").append(esc(p.version() == null ? "" : "v" + p.version()))
                    .append(p.authors().isEmpty() ? "" : " · " + esc(String.join(", ", p.authors()))).append("</span></span></span></td>")
                    .append("<td class=\"wrap\">").append(esc(p.description() == null ? "–" : p.description())).append("</td>")
                    .append("<td class=\"wrap\">").append(chips.isEmpty() ? "<span class=\"muted\">–</span>" : chips).append("</td>")
                    .append("<td>").append(status).append(self ? " <span class=\"tag\">Helmvard</span>" : "").append("</td>")
                    .append("<td class=\"actions\">").append(action).append("</td></tr>");

            for (CommandInfo c : p.commands()) {
                boolean blocked = controls.blockedCommands().contains(c.name().toLowerCase(Locale.ROOT));
                StringBuilder hint = new StringBuilder();
                for (String o : c.overrides()) hint.append("<span class=\"tag tag-warn\">").append(esc(ctx.t("überschreibt /", "overrides /") + o)).append("</span> ");
                if (c.shadowedBy() != null) hint.append("<span class=\"tag\">").append(esc(ctx.t("verdeckt durch ", "shadowed by ") + c.shadowedBy())).append("</span>");
                if (blocked) hint.append(" <span class=\"tag tag-danger\">").append(esc(ctx.t("gesperrt", "blocked"))).append("</span>");
                String act = canControl ? toggleForm("/admin/servers/command-block", key, "command", c.name(), blocked ? "unblock" : "block",
                        blocked ? ctx.t("Freigeben", "Unblock") : ctx.t("Sperren", "Block"),
                        blocked ? null : ctx.t("/" + c.name() + " auf " + key + " für alle sperren?", "Block /" + c.name() + " on " + key + " for everyone?"), !blocked) : "";
                commandRows.append("<tr><td><span class=\"mono\">/").append(esc(c.name())).append("</span>")
                        .append(c.aliases().isEmpty() ? "" : "<span class=\"who-id mono\">" + esc(String.join(", ", c.aliases().stream().map(a -> "/" + a).toList())) + "</span>")
                        .append("</td><td>").append(esc(p.name())).append("</td><td class=\"wrap\">")
                        .append(esc(c.description() == null || c.description().isBlank() ? "–" : c.description())).append("</td><td>")
                        .append(hint.isEmpty() ? "<span class=\"muted\">–</span>" : hint).append("</td><td class=\"actions\">").append(act).append("</td></tr>");
            }
        }

        String plugins = table(l, ctx.t("Plugins", "Plugins"), null, null, pluginRows.toString(), ctx.t("Keine Plugins gemeldet", "No plugins reported"),
                "Plugin", ctx.t("Was es tut", "What it does"), ctx.t("Befehle", "Commands"), "Status", "");
        String cmds = table(l, ctx.t("Befehle", "Commands"), null, null, commandRows.toString(), ctx.t("Keine Befehle", "No commands"),
                ctx.t("Befehl", "Command"), "Plugin", ctx.t("Beschreibung", "Description"), ctx.t("Hinweis", "Note"), "");

        String sub = esc((inv.software() == null ? "" : inv.software() + " " + (inv.version() == null ? "" : inv.version()) + " · ")
                + ctx.t("Stand ", "Reported ")) + time(inv.updatedIso(), true);
        return page(ctx, "servers", key, sub, back,
                "<div class=\"stack\">" + stats + noteCard + plugins + cmds + blockedCard(ctx, key, controls, canControl) + "</div>");
    }

    /** Gesperrte Befehle, auch solche ohne Plugin (z. B. Standardbefehle wie /tell). */
    private static String blockedCard(PageCtx ctx, String key, Controls controls, boolean canControl) {
        StringBuilder list = new StringBuilder();
        for (String c : controls.blockedCommands()) {
            list.append("<li><span class=\"mono\">/").append(esc(c)).append("</span>")
                    .append(canControl ? toggleForm("/admin/servers/command-block", key, "command", c, "unblock", ctx.t("Freigeben", "Unblock"), null, false) : "")
                    .append("</li>");
        }
        String form = !canControl ? "" : """
            <form class="inline-form" method="post" action="/admin/servers/command-block">
              <input type="hidden" name="serverKey" value="%s"><input type="hidden" name="action" value="block">
              %s
              <button class="btn" type="submit">%s</button>
            </form>
            """.formatted(esc(key),
                field(ctx.t("Befehl", "Command"), "<input class=\"input mono\" name=\"command\" maxlength=\"64\" placeholder=\"/tell\" required>", null),
                esc(ctx.t("Sperren", "Block")));
        return card(ctx.t("Gesperrte Befehle", "Blocked commands"),
                esc(ctx.t("Spieler bekommen einen Hinweis statt einer Ausführung", "Players get a notice instead")),
                (list.isEmpty() ? empty(ctx.t("Keine", "None")) : "<ul class=\"plain blocked-list\">" + list + "</ul>") + form);
    }

    private static String toggleForm(String path, String key, String field, String value, String action, String label, String confirm, boolean danger) {
        return "<form method=\"post\" action=\"" + path + "\"" + (confirm == null ? "" : " data-confirm=\"" + esc(confirm) + "\""
                + (danger ? " data-confirm-danger" : "")) + "><input type=\"hidden\" name=\"serverKey\" value=\"" + esc(key)
                + "\"><input type=\"hidden\" name=\"" + field + "\" value=\"" + esc(value) + "\"><input type=\"hidden\" name=\"action\" value=\""
                + action + "\"><button class=\"btn btn-sm" + (danger ? " btn-ghost" : "") + "\" type=\"submit\">" + esc(label) + "</button></form>";
    }
}
