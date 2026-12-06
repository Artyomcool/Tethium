package dev.tethium.pages;

/** The pages Tethium itself shows on the web: sign-in by key and short notices. Self-contained, no outside resources. */
final class PageTemplates {
    private PageTemplates() {}

    private static final String STYLE = """
            :root{--bg:#f4f5f8;--bg2:#e9ecf3;--card:#fff;--text:#1b1f2a;--muted:#6b7280;--line:#dfe3ea;--accent:#4f6bed;--accent2:#3d57d6;--danger:#c2410c;--dangerbg:#fff4ed;--ring:rgba(79,107,237,.25)}
            @media (prefers-color-scheme:dark){:root{--bg:#0f1218;--bg2:#161b25;--card:#1a1f2b;--text:#e8ebf2;--muted:#9aa3b2;--line:#2a3140;--accent:#7b93ff;--accent2:#93a6ff;--danger:#fb923c;--dangerbg:#2a1d14;--ring:rgba(123,147,255,.3)}}
            *{box-sizing:border-box}
            html,body{height:100%}
            body{margin:0;font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--text);background:radial-gradient(1200px 600px at 20% -10%,var(--bg2),transparent),var(--bg);display:flex;align-items:center;justify-content:center;padding:24px}
            .card{width:100%;max-width:400px;background:var(--card);border:1px solid var(--line);border-radius:18px;padding:32px 28px 26px;box-shadow:0 1px 2px rgba(0,0,0,.04),0 12px 40px rgba(20,30,60,.08)}
            .brand{display:flex;align-items:center;gap:10px;margin-bottom:22px;color:var(--muted);font-size:13px;letter-spacing:.02em}
            .logo{width:30px;height:30px;border-radius:9px;background:linear-gradient(135deg,var(--accent),#9b6bff);display:grid;place-items:center;color:#fff;font-weight:700;font-size:15px}
            h1{font-size:21px;line-height:1.25;margin:0 0 6px;font-weight:650}
            .sub{color:var(--muted);margin:0 0 22px}
            .where{display:inline-block;font:13px ui-monospace,SFMono-Regular,Consolas,monospace;background:var(--bg);border:1px solid var(--line);border-radius:7px;padding:1px 7px;color:var(--text);word-break:break-all}
            label{display:block;font-size:13px;color:var(--muted);margin:0 0 6px}
            .field{position:relative}
            input{width:100%;font:15px ui-monospace,SFMono-Regular,Consolas,monospace;color:var(--text);background:var(--card);border:1px solid var(--line);border-radius:11px;padding:12px 76px 12px 14px;outline:none;transition:border-color .15s,box-shadow .15s}
            input:focus{border-color:var(--accent);box-shadow:0 0 0 4px var(--ring)}
            .toggle{position:absolute;right:6px;top:50%;transform:translateY(-50%);border:0;background:transparent;color:var(--muted);font:13px system-ui,sans-serif;padding:6px 8px;border-radius:7px;cursor:pointer}
            .toggle:hover{color:var(--text);background:var(--bg)}
            .go{margin-top:16px;width:100%;border:0;border-radius:11px;padding:12px 16px;font:600 15px system-ui,sans-serif;color:#fff;background:var(--accent);cursor:pointer;transition:background .15s,transform .05s}
            .go:hover{background:var(--accent2)}.go:active{transform:translateY(1px)}
            .error{display:flex;gap:8px;align-items:flex-start;background:var(--dangerbg);color:var(--danger);border-radius:10px;padding:10px 12px;margin:0 0 18px;font-size:14px}
            .hint{color:var(--muted);font-size:13px;margin:16px 0 0}
            .big{font-size:40px;line-height:1;margin:0 0 14px}
            a{color:var(--accent)}
            """;

    private static String esc(String s) { return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    private static String shell(String title, String body) {
        return "<!doctype html><html lang=ru><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<meta name=robots content=noindex><title>" + esc(title) + "</title><style>" + STYLE + "</style></head><body><main class=card>"
                + "<div class=brand><div class=logo>T</div>Tethium</div>" + body + "</main></body></html>";
    }

    /** Sign-in by key. where: the page asked for (e.g. "wow/auction"); error: why the last key was refused, or null. */
    static String login(String next, String where, String error) {
        String body = "<h1>Вход по ключу</h1>"
                + "<p class=sub>" + (where == null || where.isBlank() ? "Страницы этого сайта открываются по ключу доступа." : "Чтобы открыть <span class=where>" + esc(where) + "</span>, нужен ключ доступа.") + "</p>"
                + (error == null ? "" : "<div class=error role=alert><span>⚠</span><span>" + esc(error) + "</span></div>")
                + "<form method=post action='/_login' autocomplete=off>"
                + "<input type=hidden name=next value=\"" + esc(next) + "\">"
                + "<label for=key>Ключ</label><div class=field>"
                + "<input id=key name=key type=password placeholder='tpk_…' spellcheck=false autocapitalize=off autocorrect=off required autofocus>"
                + "<button class=toggle type=button onclick=\"var i=document.getElementById('key');var s=i.type==='password';i.type=s?'text':'password';this.textContent=s?'Скрыть':'Показать'\">Показать</button></div>"
                + "<button class=go type=submit>Войти</button></form>"
                + "<p class=hint>Ключ запомнится в этом браузере. Его выдаёт владелец сайта.</p>";
        return shell("Вход по ключу", body);
    }

    /** A short notice: not found, offline, read-only and the like. */
    static String notice(String icon, String title, String text) {
        return shell(title, "<div class=big>" + esc(icon) + "</div><h1>" + esc(title) + "</h1><p class=sub style='margin:0'>" + esc(text) + "</p>");
    }
}
