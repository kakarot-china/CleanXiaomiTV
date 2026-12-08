package com.gathin.tvhome;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM HTTP router for the maintenance service: maps exact method+path entries and prefix
 * routes to handlers, and answers anything else with a 404 JSON envelope. Keeping dispatch free of
 * Android dependencies lets unit tests exercise the real route table over {@link SimpleHttp}.
 */
final class MaintenanceRouter {

    interface PrefixHandler {
        SimpleHttp.Resp handle(SimpleHttp.Req req, String tail) throws Exception;
    }

    private static final class PrefixRoute {
        final String method;
        final String prefix;
        final PrefixHandler handler;

        PrefixRoute(String method, String prefix, PrefixHandler handler) {
            this.method = method;
            this.prefix = prefix;
            this.handler = handler;
        }
    }

    private final Map<String, SimpleHttp.Handler> exact = new LinkedHashMap<>();
    private final List<PrefixRoute> prefixes = new ArrayList<>();

    MaintenanceRouter route(String method, String path, SimpleHttp.Handler handler) {
        exact.put(method + " " + path, handler);
        return this;
    }

    MaintenanceRouter prefix(String method, String prefix, PrefixHandler handler) {
        prefixes.add(new PrefixRoute(method, prefix, handler));
        return this;
    }

    SimpleHttp.Resp dispatch(SimpleHttp.Req req) throws Exception {
        SimpleHttp.Handler h = exact.get(req.method + " " + req.path);
        if (h != null) return h.handle(req);
        for (PrefixRoute p : prefixes) {
            if (p.method.equals(req.method) && req.path.startsWith(p.prefix))
                return p.handler.handle(req, req.path.substring(p.prefix.length()));
        }
        return SimpleHttp.Resp.json(404, "{\"ok\":false,\"error\":\"not found\"}");
    }
}
