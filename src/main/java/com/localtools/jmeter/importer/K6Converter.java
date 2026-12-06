package com.localtools.jmeter.importer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Converts a k6 script (.js / .mjs / .ts) into an {@link ImportModel}.
 * <p>
 * The script is parsed with {@link JsParser} and then <em>statically evaluated</em>: constants, template
 * literals, JSON.stringify, helper functions, __ENV defaults, group() and sleep() are followed, but no code is
 * ever executed. Values that only exist at run time (response data, random values, test data files) are kept as
 * JMeter variables such as {@code ${token}} and reported as warnings on the request that uses them.
 */
final class K6Converter {

    private static final int MAX_DEPTH = 12;
    private static final int MAX_UNROLL = 20;
    private static final Set<String> HTTP_METHODS = new HashSet<>(Arrays.asList(
            "get", "post", "put", "patch", "del", "delete", "head", "options", "request", "asyncRequest"));
    private static final Pattern URL_USERINFO = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*://)([^/?#@]*)@(.*)$", Pattern.DOTALL);

    private K6Converter() {
    }

    static ImportModel convert(String source, String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "k6 Import - " + fileName;
        m.type = Importer.Type.K6;
        boolean ts = fileName.toLowerCase(Locale.ROOT).endsWith(".ts");
        JsParser.Program prog = JsParser.parse(source, ts);
        for (String err : prog.errors) {
            m.warn("Part of the script could not be parsed and was skipped (" + err + ").");
        }
        new Run(m, fileName).run(prog);
        return m;
    }

    // ============================================================================================ values

    private static final class Val {
        enum K { STR, NUM, BOOL, NULL, UNDEF, OBJ, ARR, FN, RESP, DYN, FILE }

        final K k;
        String s = "";
        double n;
        boolean b;
        Map<String, Val> o;
        List<Val> a;
        JsParser.Fn fn;
        Env closure;
        Req resp;
        boolean quoted;        // DYN that is known to be a string (used when it lands inside JSON)
        boolean autoName;      // DYN named after its source expression, renamed when bound to a variable
        boolean incomplete;    // object built from something that could not be resolved
        String envName;        // DYN that stands for an environment variable
        String origin = "";
        final List<String> notes = new ArrayList<>();

        Val(K k) {
            this.k = k;
        }

        static Val str(String s) {
            Val v = new Val(K.STR);
            v.s = s;
            return v;
        }

        static Val num(String raw, double d) {
            Val v = new Val(K.NUM);
            v.s = raw;
            v.n = d;
            return v;
        }

        static Val num(double d) {
            return num(fmt(d), d);
        }

        static Val bool(boolean b) {
            Val v = new Val(K.BOOL);
            v.b = b;
            return v;
        }

        static Val nul() {
            return new Val(K.NULL);
        }

        static Val undef() {
            return new Val(K.UNDEF);
        }

        static Val obj() {
            Val v = new Val(K.OBJ);
            v.o = new LinkedHashMap<>();
            return v;
        }

        static Val arr() {
            Val v = new Val(K.ARR);
            v.a = new ArrayList<>();
            return v;
        }

        static Val dyn(String expr, boolean quoted) {
            Val v = new Val(K.DYN);
            v.s = expr;
            v.quoted = quoted;
            return v;
        }

        boolean isDyn() {
            return k == K.DYN;
        }

        boolean isStr() {
            return k == K.STR;
        }
    }

    private static final class Env {
        final Env parent;
        final Map<String, Val> vars = new HashMap<>();

        Env(Env parent) {
            this.parent = parent;
        }

        Val get(String name) {
            for (Env e = this; e != null; e = e.parent) {
                Val v = e.vars.get(name);
                if (v != null) {
                    return v;
                }
            }
            return null;
        }

        void set(String name, Val v) {
            vars.put(name, v);
        }

        void assign(String name, Val v) {
            for (Env e = this; e != null; e = e.parent) {
                if (e.vars.containsKey(name)) {
                    e.vars.put(name, v);
                    return;
                }
            }
            vars.put(name, v);
        }
    }

    private static final class Frame {
        boolean returned;
        Val value;
    }

    // ============================================================================================ formatting helpers

    static String fmt(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return String.valueOf((long) d);
        }
        return String.valueOf(d);
    }

    private static String sanitizeName(String origin) {
        String n = origin.replaceAll("[^A-Za-z0-9_.]+", "_").replaceAll("^_+|_+$", "");
        if (n.length() > 40) {
            n = n.substring(0, 40).replaceAll("_+$", "");
        }
        return n.isEmpty() ? "value" : n;
    }

    private static String shorten(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 70 ? t.substring(0, 67) + "..." : t;
    }

    static String encodeUriComponent(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || "-_.!~*'()".indexOf(c) >= 0) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    // ============================================================================================ interpreter

    private static final class Run {
        final ImportModel model;
        final String file;
        final Env global = new Env(null);
        final Map<String, String> imports = new HashMap<>();       // local name -> canonical ("http", "k6.sleep" ...)
        final Deque<ImportModel.Node> folders = new ArrayDeque<>();
        final List<String> contextNotes = new ArrayList<>();
        final Set<JsParser.Fn> called = new HashSet<>();
        final Map<String, JsParser.Fn> named = new LinkedHashMap<>();
        final Map<String, JsParser.Fn> exported = new LinkedHashMap<>();
        JsParser.Fn defaultFn;
        long pendingThink;
        final List<String> pendingWarn = new ArrayList<>();
        int depth;
        final Set<String> envSeen = new LinkedHashSet<>();

        Run(ImportModel model, String file) {
            this.model = model;
            this.file = file;
            folders.push(model.root);
        }

        // ---------------------------------------------------------------- program

        void run(JsParser.Program prog) {
            // hoist function declarations
            for (JsParser.S s : prog.body) {
                JsParser.S inner = s instanceof JsParser.Exp ? ((JsParser.Exp) s).inner : s;
                if (inner instanceof JsParser.FnDecl) {
                    JsParser.FnDecl d = (JsParser.FnDecl) inner;
                    if (d.name != null) {
                        Val f = fnVal(d.fn, global);
                        global.set(d.name, f);
                        named.put(d.name, d.fn);
                        if (s instanceof JsParser.Exp) {
                            exported.put(d.name, d.fn);
                        }
                    }
                    if (s instanceof JsParser.Exp && ((JsParser.Exp) s).isDefault) {
                        defaultFn = d.fn;
                    }
                }
            }
            Frame fr = new Frame();
            for (JsParser.S s : prog.body) {
                try {
                    topLevel(s, fr);
                } catch (RuntimeException | StackOverflowError e) {
                    model.warn("Line " + s.line + ": statement could not be evaluated (" + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ").");
                }
            }
            runEntryPoints();

            // functions that are never called but contain HTTP calls
            for (Map.Entry<String, JsParser.Fn> e : named.entrySet()) {
                JsParser.Fn f = e.getValue();
                if (!called.contains(f) && containsHttp(f)) {
                    model.warn("Function '" + e.getKey() + "' is never called from the script entry points; its requests"
                            + " are imported in the folder '" + e.getKey() + " (not called)'.");
                    runInFolder(e.getKey() + " (not called)", f, null);
                }
            }
            if (pendingThink > 0) {
                model.warn("A trailing sleep(" + fmt(pendingThink / 1000.0) + ") at the end of the script was not converted"
                        + " (a JMeter timer only delays the request it belongs to).");
            }
            for (String w : pendingWarn) {
                model.warn(w);
            }
            finish();
        }

        void topLevel(JsParser.S s, Frame fr) {
            if (s instanceof JsParser.Imp) {
                importStmt((JsParser.Imp) s);
                return;
            }
            JsParser.S inner = s instanceof JsParser.Exp ? ((JsParser.Exp) s).inner : s;
            if (s instanceof JsParser.Exp && ((JsParser.Exp) s).expr != null) {
                JsParser.N e = ((JsParser.Exp) s).expr;
                if (e instanceof JsParser.Fn) {
                    defaultFn = (JsParser.Fn) e;
                } else if (e instanceof JsParser.Id) {
                    Val v = global.get(((JsParser.Id) e).name);
                    if (v != null && v.k == Val.K.FN) {
                        defaultFn = v.fn;
                    }
                }
                return;
            }
            if (inner instanceof JsParser.FnDecl) {
                return;                         // hoisted
            }
            if (s instanceof JsParser.Exp && inner instanceof JsParser.Decl) {
                for (JsParser.Dc d : ((JsParser.Decl) inner).decls) {
                    if (d.names.size() == 1 && d.init instanceof JsParser.Fn) {
                        exported.put(d.names.get(0), (JsParser.Fn) d.init);
                    }
                    if (d.names.contains("options") && d.init != null) {
                        analyseOptions(d.init);
                    }
                }
            }
            if (inner == null) {
                return;
            }
            exec(inner, global, fr);
            if (inner instanceof JsParser.Decl) {
                for (JsParser.Dc d : ((JsParser.Decl) inner).decls) {
                    if (d.names.size() == 1 && d.init instanceof JsParser.Fn) {
                        named.put(d.names.get(0), (JsParser.Fn) d.init);
                    }
                }
            }
        }

        void importStmt(JsParser.Imp imp) {
            String from = imp.from;
            if (from.equals("k6/http")) {
                if (imp.def != null) {
                    imports.put(imp.def, "http");
                }
                if (imp.ns != null) {
                    imports.put(imp.ns, "http");
                }
                for (String[] n : imp.named) {
                    imports.put(n[1], "http." + n[0]);
                }
            } else if (from.equals("k6")) {
                for (String[] n : imp.named) {
                    imports.put(n[1], "k6." + n[0]);
                }
                if (imp.ns != null) {
                    imports.put(imp.ns, "k6");
                }
            } else if (from.startsWith("k6/encoding")) {
                for (String[] n : imp.named) {
                    imports.put(n[1], "encoding." + n[0]);
                }
                if (imp.ns != null) {
                    imports.put(imp.ns, "encoding");
                }
            } else if (from.contains("k6-utils")) {
                for (String[] n : imp.named) {
                    imports.put(n[1], "utils." + n[0]);
                }
            }
        }

        void analyseOptions(JsParser.N init) {
            Val v;
            try {
                v = eval(init, global);
            } catch (RuntimeException e) {
                return;
            }
            if (v.k == Val.K.OBJ) {
                List<String> keys = new ArrayList<>();
                for (String k : v.o.keySet()) {
                    if (Arrays.asList("vus", "duration", "iterations", "stages", "scenarios", "thresholds", "rps",
                            "maxVUs", "executor").contains(k)) {
                        keys.add(k);
                    }
                }
                if (!keys.isEmpty()) {
                    model.warn("k6 load profile options (" + String.join(", ", keys) + ") are not converted - set"
                            + " threads, ramp-up and loops in the import dialog (or the Thread Group).");
                }
            }
        }

        void runEntryPoints() {
            JsParser.Fn setup = exported.get("setup");
            JsParser.Fn teardown = exported.get("teardown");
            Val setupResult = null;
            if (setup != null) {
                setupResult = runInFolder("setup()", setup, null);
            }
            if (defaultFn != null) {
                runEntry(defaultFn, folders.peek(), setupResult);
            }
            for (Map.Entry<String, JsParser.Fn> e : exported.entrySet()) {
                String n = e.getKey();
                if (e.getValue() == defaultFn || n.equals("setup") || n.equals("teardown") || n.equals("handleSummary")
                        || n.equals("options")) {
                    continue;
                }
                runInFolder(n, e.getValue(), null);
            }
            if (teardown != null) {
                runInFolder("teardown()", teardown, setupResult);
            }
        }

        Val runInFolder(String name, JsParser.Fn f, Val firstArg) {
            ImportModel.Node folder = ImportModel.Node.folder(name);
            Val result = runEntry(f, folder, firstArg);
            if (!folder.children.isEmpty()) {
                folders.peek().children.add(folder);
            }
            return result;
        }

        Val runEntry(JsParser.Fn f, ImportModel.Node target, Val firstArg) {
            boolean push = target != folders.peek();
            if (push) {
                folders.push(target);
            }
            try {
                Env env = new Env(global);
                for (int i = 0; i < f.params.size(); i++) {
                    String p = f.params.get(i);
                    if (i == 0 && firstArg != null && firstArg.k != Val.K.UNDEF) {
                        env.set(p, firstArg);
                        continue;
                    }
                    Val d = Val.dyn("${" + sanitizeName(p) + "}", false);
                    d.notes.add("Parameter '" + p + "' of the entry function is only known at run time - mapped to ${"
                            + sanitizeName(p) + "}.");
                    env.set(p, d);
                }
                called.add(f);
                return runBody(f, env);
            } finally {
                if (push) {
                    folders.pop();
                }
            }
        }

        Val runBody(JsParser.Fn f, Env env) {
            if (f.exprBody != null) {
                return eval(f.exprBody, env);
            }
            Frame fr = new Frame();
            execBlock(f.body, env, fr);
            return fr.value == null ? Val.undef() : fr.value;
        }

        boolean containsHttp(JsParser.Fn f) {
            boolean[] found = new boolean[1];
            JsParser.visit(f, n -> {
                if (n instanceof JsParser.Call && ((JsParser.Call) n).fn instanceof JsParser.Mem) {
                    JsParser.Mem mem = (JsParser.Mem) ((JsParser.Call) n).fn;
                    if (mem.obj instanceof JsParser.Id && "http".equals(imports.get(((JsParser.Id) mem.obj).name))
                            && mem.prop != null && HTTP_METHODS.contains(mem.prop)) {
                        found[0] = true;
                    }
                }
            });
            return found[0];
        }

        // ---------------------------------------------------------------- statements

        void execBlock(List<JsParser.S> body, Env env, Frame fr) {
            if (body == null) {
                return;
            }
            for (JsParser.S s : body) {
                if (s instanceof JsParser.FnDecl && ((JsParser.FnDecl) s).name != null) {
                    JsParser.FnDecl d = (JsParser.FnDecl) s;
                    env.set(d.name, fnVal(d.fn, env));
                    named.putIfAbsent(d.name, d.fn);
                }
            }
            for (JsParser.S s : body) {
                exec(s, env, fr);
                if (fr.returned) {
                    return;
                }
            }
        }

        void exec(JsParser.S s, Env env, Frame fr) {
            if (s == null || fr.returned) {
                return;
            }
            if (s instanceof JsParser.Decl) {
                for (JsParser.Dc d : ((JsParser.Decl) s).decls) {
                    declare(d, env);
                }
            } else if (s instanceof JsParser.ExprS) {
                eval(((JsParser.ExprS) s).e, env);
            } else if (s instanceof JsParser.Blk) {
                execBlock(((JsParser.Blk) s).body, new Env(env), fr);
            } else if (s instanceof JsParser.If) {
                execIf((JsParser.If) s, env, fr);
            } else if (s instanceof JsParser.Loop) {
                execLoop((JsParser.Loop) s, env, fr);
            } else if (s instanceof JsParser.Ret) {
                JsParser.Ret r = (JsParser.Ret) s;
                fr.value = r.e == null ? Val.undef() : eval(r.e, env);
                fr.returned = true;
            } else if (s instanceof JsParser.Try) {
                JsParser.Try t = (JsParser.Try) s;
                execBlock(t.block, new Env(env), fr);
                execBlock(t.handler, new Env(env), fr);
                execBlock(t.fin, new Env(env), fr);
            } else if (s instanceof JsParser.Sw) {
                JsParser.Sw sw = (JsParser.Sw) s;
                eval(sw.disc, env);
                contextNotes.add("inside a switch statement (all branches are imported)");
                try {
                    for (List<JsParser.S> c : sw.cases) {
                        execBlock(c, new Env(env), fr);
                        fr.returned = false;
                    }
                } finally {
                    contextNotes.remove(contextNotes.size() - 1);
                }
            } else if (s instanceof JsParser.FnDecl) {
                JsParser.FnDecl d = (JsParser.FnDecl) s;
                if (d.name != null) {
                    env.set(d.name, fnVal(d.fn, env));
                }
            }
        }

        void declare(JsParser.Dc d, Env env) {
            Val v = d.init == null ? Val.undef() : eval(d.init, env);
            if (d.target instanceof JsParser.Id) {
                String name = d.names.get(0);
                env.set(name, nameIfUnknown(v, name));
                return;
            }
            for (String name : d.names) {
                Val part = null;
                if (v.k == Val.K.OBJ && v.o.containsKey(name)) {
                    part = v.o.get(name);
                }
                if (part == null && v.k == Val.K.ARR && d.target instanceof JsParser.Arr) {
                    int idx = 0;
                    for (JsParser.N it : ((JsParser.Arr) d.target).items) {
                        List<String> nm = new ArrayList<>();
                        collect(it, nm);
                        if (nm.contains(name) && idx < v.a.size()) {
                            part = v.a.get(idx);
                        }
                        idx++;
                    }
                }
                if (part == null) {
                    Val u = Val.dyn("${" + sanitizeName(name) + "}", false);
                    u.autoName = false;
                    u.notes.addAll(v.notes);
                    u.notes.add("`" + name + "` (destructured from `" + shorten(d.init == null ? name : d.init.text)
                            + "`) is only known at run time - mapped to ${" + sanitizeName(name) + "}.");
                    part = u;
                }
                env.set(name, part);
            }
        }

        void collect(JsParser.N n, List<String> out) {
            if (n instanceof JsParser.Id) {
                out.add(((JsParser.Id) n).name);
            } else if (n instanceof JsParser.Asg) {
                collect(((JsParser.Asg) n).target, out);
            } else if (n instanceof JsParser.Spread) {
                collect(((JsParser.Spread) n).e, out);
            } else if (n instanceof JsParser.Arr) {
                for (JsParser.N i : ((JsParser.Arr) n).items) {
                    collect(i, out);
                }
            } else if (n instanceof JsParser.Obj) {
                for (JsParser.Prop p : ((JsParser.Obj) n).props) {
                    if (p.value != null) {
                        collect(p.value, out);
                    }
                }
            }
        }

        /** A value computed at run time takes the name of the variable it is stored in. */
        Val nameIfUnknown(Val v, String name) {
            if (v.k == Val.K.DYN && v.autoName) {
                Val r = Val.dyn("${" + sanitizeName(name) + "}", v.quoted);
                r.notes.add("`" + name + "` = `" + shorten(v.origin) + "` is computed at run time - mapped to ${"
                        + sanitizeName(name) + "}; create it with an extractor, CSV Data Set or User Defined Variable.");
                return r;
            }
            return v;
        }

        void execIf(JsParser.If s, Env env, Frame fr) {
            Boolean c = truthy(eval(s.cond, env));
            if (c != null) {
                exec(c ? s.then : s.otherwise, new Env(env), fr);
                return;
            }
            contextNotes.add("inside an if/else whose condition `" + shorten(s.cond.text)
                    + "` is not known statically (both branches are imported)");
            try {
                Frame a = new Frame();
                exec(s.then, new Env(env), a);
                Frame b = new Frame();
                exec(s.otherwise, new Env(env), b);
                if (a.returned && b.returned) {
                    fr.returned = true;
                    fr.value = a.value;
                }
            } finally {
                contextNotes.remove(contextNotes.size() - 1);
            }
        }

        void execLoop(JsParser.Loop l, Env env, Frame fr) {
            if (l.kind.equals("of") || l.kind.equals("in")) {
                Val it = eval(l.cond, env);
                List<Val> items = null;
                if (it.k == Val.K.ARR && l.kind.equals("of")) {
                    items = it.a;
                } else if (it.k == Val.K.OBJ && l.kind.equals("in")) {
                    items = new ArrayList<>();
                    for (String k : it.o.keySet()) {
                        items.add(Val.str(k));
                    }
                }
                if (items != null && items.size() <= MAX_UNROLL) {
                    for (Val item : items) {
                        Env e = new Env(env);
                        e.set(l.var, item);
                        exec(l.body, e, fr);
                        if (fr.returned) {
                            return;
                        }
                    }
                    return;
                }
                Env e = new Env(env);
                Val d = Val.dyn("${" + sanitizeName(l.var) + "}", false);
                d.notes.add("Loop variable '" + l.var + "' takes several values at run time - mapped to ${"
                        + sanitizeName(l.var) + "}.");
                e.set(l.var, d);
                loopOnce(l, e, fr);
                return;
            }
            if (l.kind.equals("for") && unrollCounted(l, env, fr)) {
                return;
            }
            loopOnce(l, new Env(env), fr);
        }

        void loopOnce(JsParser.Loop l, Env env, Frame fr) {
            contextNotes.add("inside a " + l.kind + " loop (the loop body is imported once)");
            try {
                if (l.init != null) {
                    exec(l.init, env, fr);
                }
                exec(l.body, env, fr);
            } finally {
                contextNotes.remove(contextNotes.size() - 1);
            }
        }

        /** for (let i = 0; i < 3; i++) with constant bounds is unrolled. */
        boolean unrollCounted(JsParser.Loop l, Env env, Frame fr) {
            if (!(l.init instanceof JsParser.Decl) || ((JsParser.Decl) l.init).decls.size() != 1 || l.cond == null
                    || l.update == null) {
                return false;
            }
            JsParser.Dc d = ((JsParser.Decl) l.init).decls.get(0);
            if (!(d.target instanceof JsParser.Id) || d.init == null) {
                return false;
            }
            String var = d.names.get(0);
            Val start = eval(d.init, env);
            if (start.k != Val.K.NUM || !(l.cond instanceof JsParser.Bin)) {
                return false;
            }
            JsParser.Bin c = (JsParser.Bin) l.cond;
            if (!(c.l instanceof JsParser.Id) || !((JsParser.Id) c.l).name.equals(var)) {
                return false;
            }
            Val limit = eval(c.r, env);
            double step;
            if (l.update instanceof JsParser.Un && ((JsParser.Un) l.update).op.equals("post++")
                    || l.update instanceof JsParser.Un && ((JsParser.Un) l.update).op.equals("++")) {
                step = 1;
            } else if (l.update instanceof JsParser.Asg && ((JsParser.Asg) l.update).op.equals("+=")) {
                Val st = eval(((JsParser.Asg) l.update).value, env);
                if (st.k != Val.K.NUM || st.n <= 0) {
                    return false;
                }
                step = st.n;
            } else {
                return false;
            }
            if (limit.k != Val.K.NUM || !(c.op.equals("<") || c.op.equals("<="))) {
                return false;
            }
            List<Double> values = new ArrayList<>();
            for (double i = start.n; c.op.equals("<") ? i < limit.n : i <= limit.n; i += step) {
                values.add(i);
                if (values.size() > MAX_UNROLL) {
                    return false;
                }
            }
            for (double i : values) {
                Env e = new Env(env);
                e.set(var, Val.num(i));
                exec(l.body, e, fr);
                if (fr.returned) {
                    break;
                }
            }
            return true;
        }

        // ---------------------------------------------------------------- expressions

        Val fnVal(JsParser.Fn f, Env closure) {
            Val v = new Val(Val.K.FN);
            v.fn = f;
            v.closure = closure;
            return v;
        }

        Val unknown(String origin) {
            String name = sanitizeName(origin);
            Val v = Val.dyn("${" + name + "}", false);
            v.autoName = true;
            v.origin = origin;
            v.notes.add("`" + shorten(origin) + "` is computed at run time and cannot be resolved without running the"
                    + " script - mapped to ${" + name + "}.");
            return v;
        }

        Val eval(JsParser.N n, Env env) {
            if (n == null) {
                return Val.undef();
            }
            if (n instanceof JsParser.Str) {
                return Val.str(((JsParser.Str) n).v);
            }
            if (n instanceof JsParser.Num) {
                JsParser.Num x = (JsParser.Num) n;
                return Double.isNaN(x.v) ? unknown(n.text) : Val.num(x.raw.matches("[0-9]+(\\.[0-9]+)?") ? x.raw : fmt(x.v), x.v);
            }
            if (n instanceof JsParser.Bool) {
                return Val.bool(((JsParser.Bool) n).v);
            }
            if (n instanceof JsParser.Null) {
                return Val.nul();
            }
            if (n instanceof JsParser.Id) {
                return ident((JsParser.Id) n, env);
            }
            if (n instanceof JsParser.Tpl) {
                return template((JsParser.Tpl) n, env);
            }
            if (n instanceof JsParser.Mem) {
                return member((JsParser.Mem) n, env);
            }
            if (n instanceof JsParser.Call) {
                return call((JsParser.Call) n, env);
            }
            if (n instanceof JsParser.Obj) {
                return object((JsParser.Obj) n, env);
            }
            if (n instanceof JsParser.Arr) {
                Val a = Val.arr();
                for (JsParser.N it : ((JsParser.Arr) n).items) {
                    if (it instanceof JsParser.Spread) {
                        Val sp = eval(((JsParser.Spread) it).e, env);
                        if (sp.k == Val.K.ARR) {
                            a.a.addAll(sp.a);
                        } else {
                            a.a.add(sp);
                        }
                    } else {
                        a.a.add(eval(it, env));
                    }
                }
                return a;
            }
            if (n instanceof JsParser.Bin) {
                return binary((JsParser.Bin) n, env);
            }
            if (n instanceof JsParser.Un) {
                return unary((JsParser.Un) n, env);
            }
            if (n instanceof JsParser.Cond) {
                JsParser.Cond c = (JsParser.Cond) n;
                Boolean t = truthy(eval(c.c, env));
                if (t == null) {
                    Val v = eval(c.a, env);
                    Val copy = copyOf(v);
                    copy.notes.add("Ternary `" + shorten(n.text) + "`: the condition is not known statically, the first"
                            + " branch was used.");
                    return copy;
                }
                return eval(t ? c.a : c.b, env);
            }
            if (n instanceof JsParser.Asg) {
                JsParser.Asg a = (JsParser.Asg) n;
                Val v = eval(a.value, env);
                if (a.op.equals("+=") && a.target instanceof JsParser.Id) {
                    Val old = env.get(((JsParser.Id) a.target).name);
                    if (old != null) {
                        v = plus(old, v);
                    }
                }
                if (a.target instanceof JsParser.Id) {
                    String name = ((JsParser.Id) a.target).name;
                    v = nameIfUnknown(v, name);
                    env.assign(name, v);
                } else if (a.target instanceof JsParser.Mem) {
                    JsParser.Mem m = (JsParser.Mem) a.target;
                    Val o = eval(m.obj, env);
                    if (o.k == Val.K.OBJ) {
                        String key = m.prop != null ? m.prop : staticKey(eval(m.idx, env));
                        if (key != null) {
                            o.o.put(key, v);
                        } else {
                            o.incomplete = true;
                        }
                    }
                }
                return v;
            }
            if (n instanceof JsParser.Fn) {
                return fnVal((JsParser.Fn) n, env);
            }
            return unknown(n.text);
        }

        Val copyOf(Val v) {
            Val c = new Val(v.k);
            c.s = v.s;
            c.n = v.n;
            c.b = v.b;
            c.o = v.o;
            c.a = v.a;
            c.fn = v.fn;
            c.closure = v.closure;
            c.resp = v.resp;
            c.quoted = v.quoted;
            c.autoName = v.autoName;
            c.incomplete = v.incomplete;
            c.envName = v.envName;
            c.origin = v.origin;
            c.notes.addAll(v.notes);
            return c;
        }

        String staticKey(Val v) {
            return v.k == Val.K.STR || v.k == Val.K.NUM ? v.s : null;
        }

        Val ident(JsParser.Id id, Env env) {
            Val v = env.get(id.name);
            if (v != null) {
                return v;
            }
            switch (id.name) {
                case "undefined":
                    return Val.undef();
                case "__VU":
                    return Val.dyn("${__threadNum}", false);
                case "__ITER": {
                    Val d = Val.dyn("${__iter}", false);
                    d.notes.add("__ITER (iteration number) has no direct JMeter equivalent - mapped to ${__iter}.");
                    return d;
                }
                case "Infinity":
                    return Val.num("Infinity", Double.POSITIVE_INFINITY);
                case "NaN":
                    return Val.num("NaN", Double.NaN);
                default:
                    break;
            }
            return unknown(id.name);
        }

        Val template(JsParser.Tpl t, Env env) {
            Val acc = Val.str("");
            for (Object part : t.parts) {
                Val pv = part instanceof String ? Val.str((String) part) : eval((JsParser.N) part, env);
                acc = concat(acc, pv);
            }
            return acc;
        }

        Val concat(Val a, Val b) {
            if (!a.isDyn() && !b.isDyn() && a.k != Val.K.OBJ && b.k != Val.K.OBJ) {
                return Val.str(str(a) + str(b));
            }
            Val r = Val.dyn(str(a) + str(b), true);
            r.notes.addAll(a.notes);
            for (String s : b.notes) {
                if (!r.notes.contains(s)) {
                    r.notes.add(s);
                }
            }
            if (a.envName != null || b.envName != null) {
                // composite of an environment variable and text is a plain dynamic string
                r.envName = null;
            }
            return r;
        }

        Val plus(Val a, Val b) {
            if (a.k == Val.K.NUM && b.k == Val.K.NUM) {
                return Val.num(a.n + b.n);
            }
            return concat(a, b);
        }

        String str(Val v) {
            switch (v.k) {
                case STR: case NUM: case DYN:
                    return v.s;
                case BOOL:
                    return String.valueOf(v.b);
                case NULL:
                    return "null";
                case UNDEF:
                    return "undefined";
                case ARR: {
                    StringBuilder sb = new StringBuilder();
                    for (int idx = 0; idx < v.a.size(); idx++) {
                        Val i = v.a.get(idx);
                        if (idx > 0) {
                            sb.append(',');
                        }
                        sb.append(i.k == Val.K.NULL || i.k == Val.K.UNDEF ? "" : str(i));
                    }
                    return sb.toString();
                }
                case OBJ:
                    return "[object Object]";
                default:
                    return "";
            }
        }

        Boolean truthy(Val v) {
            switch (v.k) {
                case STR:
                    return !v.s.isEmpty();
                case NUM:
                    return v.n != 0 && !Double.isNaN(v.n);
                case BOOL:
                    return v.b;
                case NULL: case UNDEF:
                    return false;
                case DYN:
                    return null;
                default:
                    return true;
            }
        }

        Val member(JsParser.Mem m, Env env) {
            if (m.obj instanceof JsParser.Id && ((JsParser.Id) m.obj).name.equals("__ENV") && env.get("__ENV") == null) {
                String key = m.prop != null ? m.prop : staticKey(eval(m.idx, env));
                if (key == null) {
                    return unknown(m.text);
                }
                Val d = Val.dyn("${" + key + "}", true);
                d.envName = key;
                envSeen.add(key);
                return d;
            }
            Val o = eval(m.obj, env);
            String key = m.prop != null ? m.prop : null;
            Val idx = null;
            if (m.prop == null) {
                idx = eval(m.idx, env);
                key = staticKey(idx);
            }
            if (o.k == Val.K.OBJ && key != null) {
                Val v = o.o.get(key);
                if (v != null) {
                    return v;
                }
                return o.incomplete ? unknown(m.text) : Val.undef();
            }
            if (o.k == Val.K.ARR) {
                if ("length".equals(key)) {
                    return Val.num(o.a.size());
                }
                if (idx != null && idx.k == Val.K.NUM) {
                    int i = (int) idx.n;
                    return i >= 0 && i < o.a.size() ? o.a.get(i) : Val.undef();
                }
            }
            if (o.k == Val.K.STR && "length".equals(key)) {
                return Val.num(o.s.length());
            }
            if (o.k == Val.K.UNDEF || o.k == Val.K.NULL) {
                return unknown(m.text);
            }
            Val u = unknown(m.text);
            u.notes.addAll(0, o.notes);
            return u;
        }

        Val object(JsParser.Obj o, Env env) {
            Val v = Val.obj();
            for (JsParser.Prop p : o.props) {
                if (p.spread) {
                    Val sp = eval(p.value, env);
                    if (sp.k == Val.K.OBJ) {
                        v.o.putAll(sp.o);
                        v.incomplete |= sp.incomplete;
                    } else if (sp.k != Val.K.NULL && sp.k != Val.K.UNDEF) {
                        v.incomplete = true;
                        v.notes.addAll(sp.notes);
                        v.notes.add("`..." + shorten(p.value.text) + "` could not be resolved; its properties are missing.");
                    }
                    continue;
                }
                String key = p.key;
                if (p.keyExpr != null) {
                    key = staticKey(eval(p.keyExpr, env));
                }
                if (key == null) {
                    v.incomplete = true;
                    v.notes.add("A computed property name could not be resolved.");
                    continue;
                }
                v.o.put(key, eval(p.value, env));
            }
            return v;
        }

        Val binary(JsParser.Bin b, Env env) {
            String op = b.op;
            Val l = eval(b.l, env);
            if (op.equals("||") || op.equals("??") || op.equals("&&")) {
                if (op.equals("||") || op.equals("??")) {
                    if (l.envName != null) {
                        Val r = eval(b.r, env);
                        if (r.k == Val.K.STR || r.k == Val.K.NUM) {
                            model.variables.putIfAbsent(l.envName, r.s);
                        }
                        return l;
                    }
                    Boolean t = op.equals("??") ? Boolean.valueOf(l.k != Val.K.NULL && l.k != Val.K.UNDEF && l.k != Val.K.DYN)
                            : truthy(l);
                    if (op.equals("??") && l.k == Val.K.DYN) {
                        t = null;
                    }
                    if (t == null) {
                        return l;
                    }
                    return t ? l : eval(b.r, env);
                }
                Boolean t = truthy(l);
                if (t == null) {
                    return l;
                }
                return t ? eval(b.r, env) : l;
            }
            Val r = eval(b.r, env);
            switch (op) {
                case "+":
                    return plus(l, r);
                case "-": case "*": case "/": case "%": case "**":
                    if (l.k == Val.K.NUM && r.k == Val.K.NUM) {
                        double x = l.n;
                        double y = r.n;
                        double res = op.equals("-") ? x - y : op.equals("*") ? x * y : op.equals("/") ? x / y
                                : op.equals("%") ? x % y : Math.pow(x, y);
                        return Val.num(res);
                    }
                    return unknown(b.text);
                case "===": case "==": case "!==": case "!=": {
                    if (l.isDyn() || r.isDyn() || l.k == Val.K.OBJ || r.k == Val.K.OBJ || l.k == Val.K.ARR || r.k == Val.K.ARR) {
                        return unknown(b.text);
                    }
                    boolean eq = op.length() == 3 ? l.k == r.k && str(l).equals(str(r)) : str(l).equals(str(r));
                    return Val.bool(op.startsWith("!") ? !eq : eq);
                }
                case "<": case ">": case "<=": case ">=": {
                    if (l.k == Val.K.NUM && r.k == Val.K.NUM) {
                        boolean res = op.equals("<") ? l.n < r.n : op.equals(">") ? l.n > r.n : op.equals("<=") ? l.n <= r.n : l.n >= r.n;
                        return Val.bool(res);
                    }
                    return unknown(b.text);
                }
                default:
                    return unknown(b.text);
            }
        }

        Val unary(JsParser.Un u, Env env) {
            Val v = eval(u.e, env);
            switch (u.op) {
                case "!": {
                    Boolean t = truthy(v);
                    return t == null ? unknown(u.text) : Val.bool(!t);
                }
                case "-":
                    return v.k == Val.K.NUM ? Val.num(-v.n) : unknown(u.text);
                case "+":
                    return v.k == Val.K.NUM ? v : unknown(u.text);
                case "await":
                    return v;
                case "void":
                    return Val.undef();
                case "typeof":
                    return v.isDyn() ? unknown(u.text) : Val.str(typeOf(v));
                default:
                    return v;
            }
        }

        String typeOf(Val v) {
            switch (v.k) {
                case STR: return "string";
                case NUM: return "number";
                case BOOL: return "boolean";
                case UNDEF: return "undefined";
                case FN: return "function";
                default: return "object";
            }
        }

        // ---------------------------------------------------------------- calls

        List<Val> evalArgs(List<JsParser.N> args, Env env) {
            List<Val> out = new ArrayList<>();
            for (JsParser.N a : args) {
                if (a instanceof JsParser.Spread) {
                    Val sp = eval(((JsParser.Spread) a).e, env);
                    if (sp.k == Val.K.ARR) {
                        out.addAll(sp.a);
                    } else {
                        out.add(sp);
                    }
                } else {
                    out.add(eval(a, env));
                }
            }
            return out;
        }

        /** Canonical name of a callee such as http.get -> "http.get", sleep -> "k6.sleep"; null when not an import. */
        String canonical(JsParser.N fn) {
            if (fn instanceof JsParser.Id) {
                String c = imports.get(((JsParser.Id) fn).name);
                return c;
            }
            if (fn instanceof JsParser.Mem && ((JsParser.Mem) fn).prop != null && ((JsParser.Mem) fn).obj instanceof JsParser.Id) {
                String base = imports.get(((JsParser.Id) ((JsParser.Mem) fn).obj).name);
                if (base != null) {
                    return base + "." + ((JsParser.Mem) fn).prop;
                }
                // k6 scripts without an explicit import of k6/http still use "http."
                String nm = ((JsParser.Id) ((JsParser.Mem) fn).obj).name;
                if (nm.equals("http") && imports.values().stream().noneMatch("http"::equals)) {
                    return "http." + ((JsParser.Mem) fn).prop;
                }
            }
            return null;
        }

        Val call(JsParser.Call c, Env env) {
            String canon = canonical(c.fn);
            if (canon != null) {
                Val r = k6Call(canon, c, env);
                if (r != null) {
                    return r;
                }
            }
            if (c.fn instanceof JsParser.Id) {
                String name = ((JsParser.Id) c.fn).name;
                Val local = env.get(name);
                if (local != null && local.k == Val.K.FN) {
                    return callFn(local, evalArgs(c.args, env));
                }
                return globalFn(name, c, env);
            }
            if (c.fn instanceof JsParser.Mem) {
                return methodCall(c, (JsParser.Mem) c.fn, env);
            }
            if (c.fn instanceof JsParser.Fn) {
                return callFn(fnVal((JsParser.Fn) c.fn, env), evalArgs(c.args, env));
            }
            evalArgs(c.args, env);
            return unknown(c.text);
        }

        Val callFn(Val f, List<Val> args) {
            if (depth >= MAX_DEPTH) {
                model.warn("Function nesting is too deep to follow (limit " + MAX_DEPTH + ") - recursion was stopped.");
                return unknown("recursion");
            }
            depth++;
            try {
                called.add(f.fn);
                Env e = new Env(f.closure == null ? global : f.closure);
                for (int i = 0; i < f.fn.params.size(); i++) {
                    String p = f.fn.params.get(i);
                    JsParser.N def = i < f.fn.defaults.size() ? f.fn.defaults.get(i) : null;
                    Val v = i < args.size() ? args.get(i) : null;
                    if (v == null || v.k == Val.K.UNDEF) {
                        v = def != null ? eval(def, e) : Val.undef();
                    }
                    e.set(p, v);
                }
                return runBody(f.fn, e);
            } finally {
                depth--;
            }
        }

        Val globalFn(String name, JsParser.Call c, Env env) {
            List<Val> a = evalArgs(c.args, env);
            Val a0 = a.isEmpty() ? Val.undef() : a.get(0);
            switch (name) {
                case "encodeURIComponent": case "encodeURI":
                    if (!a0.isDyn()) {
                        return Val.str(encodeUriComponent(str(a0)));
                    }
                    return derived("${__urlencode(" + a0.s + ")}", a0, true);
                case "String":
                    return a0.isDyn() ? a0 : Val.str(str(a0));
                case "Number": case "parseInt": case "parseFloat":
                    if (a0.k == Val.K.NUM) {
                        return a0;
                    }
                    if (a0.k == Val.K.STR) {
                        try {
                            return Val.num(Double.parseDouble(a0.s.trim()));
                        } catch (NumberFormatException e) {
                            return unknown(c.text);
                        }
                    }
                    return a0.isDyn() ? a0 : unknown(c.text);
                case "btoa":
                    return base64(a0, c);
                case "open":
                    return unknown(c.text);
                case "fail": case "require":
                    return Val.undef();
                default:
                    break;
            }
            return unknown(c.text);
        }

        Val derived(String expr, Val from, boolean quoted) {
            Val v = Val.dyn(expr, quoted);
            v.notes.addAll(from.notes);
            return v;
        }

        Val base64(Val a0, JsParser.Call c) {
            if (a0.k == Val.K.STR) {
                return Val.str(Base64.getEncoder().encodeToString(a0.s.getBytes(StandardCharsets.UTF_8)));
            }
            return unknown(c.text);
        }

        Val k6Call(String canon, JsParser.Call c, Env env) {
            switch (canon) {
                case "k6.sleep":
                    sleep(evalArgs(c.args, env), c);
                    return Val.undef();
                case "k6.check":
                    return check(c, env);
                case "k6.group":
                    return group(c, env);
                case "k6.fail":
                    evalArgs(c.args, env);
                    return Val.undef();
                case "http.file": {
                    List<Val> a = evalArgs(c.args, env);
                    Val f = new Val(Val.K.FILE);
                    f.s = a.size() > 1 ? str(a.get(1)) : "file";
                    return f;
                }
                case "http.url": {
                    List<Val> a = evalArgs(c.args, env);
                    return a.isEmpty() ? Val.str("") : a.get(0);
                }
                case "http.batch":
                    return batch(c, env);
                case "http.cookieJar": case "http.setResponseCallback": case "http.expectedStatuses":
                    evalArgs(c.args, env);
                    return Val.undef();
                case "encoding.b64encode": {
                    List<Val> a = evalArgs(c.args, env);
                    return a.isEmpty() ? unknown(c.text) : base64(a.get(0), c);
                }
                case "utils.uuidv4":
                    return Val.dyn("${__UUID()}", true);
                case "utils.randomString": {
                    List<Val> a = evalArgs(c.args, env);
                    String len = !a.isEmpty() && a.get(0).k == Val.K.NUM ? a.get(0).s : "8";
                    String chars = a.size() > 1 && a.get(1).k == Val.K.STR ? a.get(1).s : "abcdefghijklmnopqrstuvwxyz";
                    return Val.dyn("${__RandomString(" + len + "," + chars + ")}", true);
                }
                case "utils.randomIntBetween": {
                    List<Val> a = evalArgs(c.args, env);
                    if (a.size() >= 2 && a.get(0).k == Val.K.NUM && a.get(1).k == Val.K.NUM) {
                        return Val.dyn("${__Random(" + a.get(0).s + "," + a.get(1).s + ")}", false);
                    }
                    return unknown(c.text);
                }
                default:
                    break;
            }
            String[] parts = canon.split("\\.", 2);
            if (parts[0].equals("http") && parts.length == 2 && HTTP_METHODS.contains(parts[1])) {
                return http(parts[1], evalArgs(c.args, env), c);
            }
            return null;
        }

        void sleep(List<Val> a, JsParser.Call c) {
            Val v = a.isEmpty() ? Val.undef() : a.get(0);
            if (v.k == Val.K.NUM) {
                pendingThink += Math.round(v.n * 1000);
            } else {
                pendingWarn.add("sleep(" + shorten(c.args.isEmpty() ? "" : c.args.get(0).text) + ") on line " + c.line
                        + " has a run-time value and was not converted to a timer.");
            }
        }

        Val group(JsParser.Call c, Env env) {
            List<Val> a = evalArgs(c.args, env);
            String name = a.isEmpty() ? "group" : str(a.get(0));
            Val f = a.size() > 1 ? a.get(1) : Val.undef();
            ImportModel.Node g = ImportModel.Node.page(name);
            int before = folders.peek().children.size();
            folders.peek().children.add(g);
            folders.push(g);
            Val result = Val.undef();
            try {
                if (f.k == Val.K.FN) {
                    result = callFn(f, new ArrayList<Val>());
                }
            } finally {
                folders.pop();
            }
            if (g.children.isEmpty()) {
                folders.peek().children.remove(g);
            }
            return result;
        }

        // ---------------------------------------------------------------- checks

        Val check(JsParser.Call c, Env env) {
            List<Val> a = evalArgs(c.args, env);
            if (a.size() < 2) {
                return Val.bool(true);
            }
            Val target = a.get(0);
            Val spec = a.get(1);
            if (spec.k != Val.K.OBJ) {
                return Val.bool(true);
            }
            Set<Integer> codes = new TreeSet<>();
            List<String> other = new ArrayList<>();
            for (Map.Entry<String, Val> e : spec.o.entrySet()) {
                Set<Integer> found = new TreeSet<>();
                if (e.getValue().k == Val.K.FN) {
                    statusCodes(e.getValue().fn, found);
                }
                if (found.isEmpty()) {
                    other.add(e.getKey());
                } else {
                    codes.addAll(found);
                }
            }
            if (target.k != Val.K.RESP) {
                model.warn("check() on line " + c.line + " is applied to a value that is not a single HTTP response and"
                        + " was not converted.");
                return Val.bool(true);
            }
            Req r = target.resp;
            if (codes.size() == 1) {
                r.expectedStatus = codes.iterator().next();
            } else if (codes.size() > 1) {
                r.warn("check() accepts several status codes " + codes + "; no single Response Code assertion was created.");
            }
            for (String name : other) {
                r.warn("check '" + name + "' (not a plain status check) was not converted.");
            }
            return Val.bool(true);
        }

        void statusCodes(JsParser.Fn f, Set<Integer> out) {
            JsParser.visit(f, n -> {
                if (n instanceof JsParser.Bin) {
                    JsParser.Bin b = (JsParser.Bin) n;
                    if (b.op.equals("===") || b.op.equals("==")) {
                        Integer code = statusCompare(b.l, b.r);
                        if (code == null) {
                            code = statusCompare(b.r, b.l);
                        }
                        if (code != null) {
                            out.add(code);
                        }
                    }
                } else if (n instanceof JsParser.Call && ((JsParser.Call) n).fn instanceof JsParser.Mem
                        && "includes".equals(((JsParser.Mem) ((JsParser.Call) n).fn).prop)
                        && ((JsParser.Mem) ((JsParser.Call) n).fn).obj instanceof JsParser.Arr
                        && ((JsParser.Call) n).args.size() == 1 && isStatus(((JsParser.Call) n).args.get(0))) {
                    for (JsParser.N it : ((JsParser.Arr) ((JsParser.Mem) ((JsParser.Call) n).fn).obj).items) {
                        if (it instanceof JsParser.Num) {
                            out.add((int) ((JsParser.Num) it).v);
                        }
                    }
                }
            });
        }

        Integer statusCompare(JsParser.N a, JsParser.N b) {
            if (isStatus(a) && b instanceof JsParser.Num) {
                return (int) ((JsParser.Num) b).v;
            }
            return null;
        }

        boolean isStatus(JsParser.N n) {
            return n instanceof JsParser.Mem && "status".equals(((JsParser.Mem) n).prop);
        }

        // ---------------------------------------------------------------- JSON / methods

        Val methodCall(JsParser.Call c, JsParser.Mem m, Env env) {
            String prop = m.prop;
            if (m.obj instanceof JsParser.Id && env.get(((JsParser.Id) m.obj).name) == null) {
                String obj = ((JsParser.Id) m.obj).name;
                List<Val> a = evalArgs(c.args, env);
                Val a0 = a.isEmpty() ? Val.undef() : a.get(0);
                switch (obj + "." + prop) {
                    case "JSON.stringify":
                        return jsonStringify(a);
                    case "JSON.parse":
                        if (a0.k == Val.K.STR) {
                            try {
                                return fromJson(JsonParser.parseString(a0.s));
                            } catch (RuntimeException e) {
                                return unknown(c.text);
                            }
                        }
                        return unknown(c.text);
                    case "Object.keys": {
                        if (a0.k == Val.K.OBJ && !a0.incomplete) {
                            Val r = Val.arr();
                            for (String k : a0.o.keySet()) {
                                r.a.add(Val.str(k));
                            }
                            return r;
                        }
                        return unknown(c.text);
                    }
                    case "Object.values": {
                        if (a0.k == Val.K.OBJ && !a0.incomplete) {
                            Val r = Val.arr();
                            r.a.addAll(a0.o.values());
                            return r;
                        }
                        return unknown(c.text);
                    }
                    case "Object.entries": {
                        if (a0.k == Val.K.OBJ && !a0.incomplete) {
                            Val r = Val.arr();
                            for (Map.Entry<String, Val> e : a0.o.entrySet()) {
                                Val pair = Val.arr();
                                pair.a.add(Val.str(e.getKey()));
                                pair.a.add(e.getValue());
                                r.a.add(pair);
                            }
                            return r;
                        }
                        return unknown(c.text);
                    }
                    case "Object.assign": {
                        Val r = Val.obj();
                        for (Val v : a) {
                            if (v.k == Val.K.OBJ) {
                                r.o.putAll(v.o);
                                r.incomplete |= v.incomplete;
                            } else if (v.isDyn()) {
                                r.incomplete = true;
                            }
                        }
                        return r;
                    }
                    case "Math.random":
                        return Val.dyn("${__Random(0,1000000)}", false);
                    case "Math.floor": case "Math.round": case "Math.ceil":
                        if (prop.equals("floor") && !c.args.isEmpty()) {
                            Val rnd = randomInt(c.args.get(0), env);
                            if (rnd != null) {
                                return rnd;
                            }
                        }
                        if (a0.k == Val.K.NUM) {
                            double d = obj.equals("Math") && prop.equals("floor") ? Math.floor(a0.n)
                                    : prop.equals("ceil") ? Math.ceil(a0.n) : Math.round(a0.n);
                            return Val.num(d);
                        }
                        return unknown(c.text);
                    case "Date.now":
                        return Val.dyn("${__time()}", false);
                    case "encoding.b64encode":
                        return a0.isDyn() || a0.k != Val.K.STR ? unknown(c.text) : base64(a0, c);
                    case "console.log": case "console.info": case "console.warn": case "console.error":
                    case "console.debug":
                        return Val.undef();
                    default:
                        break;
                }
                return unknown(c.text);
            }
            Val o = eval(m.obj, env);
            List<Val> a = evalArgs(c.args, env);
            Val a0 = a.isEmpty() ? Val.undef() : a.get(0);
            if (o.k == Val.K.RESP) {
                return unknown(c.text);
            }
            if (o.k == Val.K.STR && prop != null) {
                switch (prop) {
                    case "toLowerCase":
                        return Val.str(o.s.toLowerCase(Locale.ROOT));
                    case "toUpperCase":
                        return Val.str(o.s.toUpperCase(Locale.ROOT));
                    case "trim":
                        return Val.str(o.s.trim());
                    case "toString":
                        return o;
                    case "concat": {
                        Val r = o;
                        for (Val v : a) {
                            r = concat(r, v);
                        }
                        return r;
                    }
                    case "replace": case "replaceAll":
                        if (a.size() == 2 && a0.k == Val.K.STR && a.get(1).k == Val.K.STR) {
                            return Val.str(prop.equals("replace") ? o.s.replaceFirst(Pattern.quote(a0.s),
                                    Matcher.quoteReplacement(a.get(1).s)) : o.s.replace(a0.s, a.get(1).s));
                        }
                        return unknown(c.text);
                    case "split":
                        if (a0.k == Val.K.STR) {
                            Val r = Val.arr();
                            for (String p : o.s.split(Pattern.quote(a0.s), -1)) {
                                r.a.add(Val.str(p));
                            }
                            return r;
                        }
                        return unknown(c.text);
                    default:
                        return unknown(c.text);
                }
            }
            if (o.k == Val.K.ARR && prop != null) {
                switch (prop) {
                    case "join": {
                        String sep = a0.k == Val.K.UNDEF ? "," : str(a0);
                        Val r = Val.str("");
                        for (int i = 0; i < o.a.size(); i++) {
                            r = concat(r, Val.str(i == 0 ? "" : sep));
                            r = concat(r, o.a.get(i));
                        }
                        return r;
                    }
                    case "map": case "forEach": {
                        if (a0.k != Val.K.FN) {
                            return unknown(c.text);
                        }
                        Val res = Val.arr();
                        for (int i = 0; i < o.a.size(); i++) {
                            List<Val> args = new ArrayList<>();
                            args.add(o.a.get(i));
                            args.add(Val.num(i));
                            res.a.add(callFn(a0, args));
                        }
                        return prop.equals("map") ? res : Val.undef();
                    }
                    case "push":
                        o.a.addAll(a);
                        return Val.num(o.a.size());
                    case "concat": {
                        Val r = Val.arr();
                        r.a.addAll(o.a);
                        for (Val v : a) {
                            if (v.k == Val.K.ARR) {
                                r.a.addAll(v.a);
                            } else {
                                r.a.add(v);
                            }
                        }
                        return r;
                    }
                    default:
                        return unknown(c.text);
                }
            }
            if (o.k == Val.K.NUM && "toString".equals(prop)) {
                return Val.str(o.s);
            }
            Val u = unknown(c.text);
            u.notes.addAll(0, o.notes);
            return u;
        }

        /** Math.random() * N (either order) -> ${__Random(0,N-1)}; null when the expression has another shape. */
        Val randomInt(JsParser.N n, Env env) {
            if (!(n instanceof JsParser.Bin) || !((JsParser.Bin) n).op.equals("*")) {
                return null;
            }
            JsParser.Bin b = (JsParser.Bin) n;
            JsParser.N rnd = isMathRandom(b.l) ? b.l : isMathRandom(b.r) ? b.r : null;
            if (rnd == null) {
                return null;
            }
            Val limit = eval(rnd == b.l ? b.r : b.l, env);
            if (limit.k != Val.K.NUM || limit.n < 1) {
                return null;
            }
            return Val.dyn("${__Random(0," + fmt(limit.n - 1) + ")}", false);
        }

        boolean isMathRandom(JsParser.N n) {
            return n instanceof JsParser.Call && ((JsParser.Call) n).fn instanceof JsParser.Mem
                    && "random".equals(((JsParser.Mem) ((JsParser.Call) n).fn).prop)
                    && ((JsParser.Mem) ((JsParser.Call) n).fn).obj instanceof JsParser.Id
                    && "Math".equals(((JsParser.Id) ((JsParser.Mem) ((JsParser.Call) n).fn).obj).name);
        }

        Val fromJson(JsonElement e) {
            if (e == null || e.isJsonNull()) {
                return Val.nul();
            }
            if (e.isJsonPrimitive()) {
                JsonPrimitive p = e.getAsJsonPrimitive();
                if (p.isBoolean()) {
                    return Val.bool(p.getAsBoolean());
                }
                if (p.isNumber()) {
                    return Val.num(p.getAsString(), p.getAsDouble());
                }
                return Val.str(p.getAsString());
            }
            if (e.isJsonArray()) {
                Val r = Val.arr();
                for (JsonElement i : (JsonArray) e) {
                    r.a.add(fromJson(i));
                }
                return r;
            }
            Val r = Val.obj();
            for (Map.Entry<String, JsonElement> en : ((JsonObject) e).entrySet()) {
                r.o.put(en.getKey(), fromJson(en.getValue()));
            }
            return r;
        }

        Val jsonStringify(List<Val> a) {
            if (a.isEmpty()) {
                return Val.undef();
            }
            int indent = 0;
            if (a.size() > 2) {
                if (a.get(2).k == Val.K.NUM) {
                    indent = (int) Math.min(10, Math.max(0, a.get(2).n));
                } else if (a.get(2).k == Val.K.STR) {
                    indent = Math.min(10, a.get(2).s.length());
                }
            }
            Val root = a.get(0);
            if (root.isDyn()) {
                return root;
            }
            Val out = Val.dyn("", true);
            boolean[] dynamic = new boolean[1];
            String json = toJson(root, indent, 0, out.notes, dynamic);
            if (json == null) {
                return Val.undef();
            }
            if (!dynamic[0]) {
                return Val.str(json);
            }
            out.s = json;
            return out;
        }

        String toJson(Val v, int indent, int level, List<String> notes, boolean[] dynamic) {
            switch (v.k) {
                case STR:
                    return quote(v.s, false);
                case NUM:
                    return v.s.equals("NaN") || v.s.equals("Infinity") ? "null" : v.s;
                case BOOL:
                    return String.valueOf(v.b);
                case NULL:
                    return "null";
                case DYN:
                    dynamic[0] = true;
                    for (String n : v.notes) {
                        if (!notes.contains(n)) {
                            notes.add(n);
                        }
                    }
                    return v.quoted ? quote(v.s, true) : v.s;
                case ARR: {
                    if (v.a.isEmpty()) {
                        return "[]";
                    }
                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 0; i < v.a.size(); i++) {
                        if (i > 0) {
                            sb.append(',');
                        }
                        newline(sb, indent, level + 1);
                        String j = toJson(v.a.get(i), indent, level + 1, notes, dynamic);
                        sb.append(j == null ? "null" : j);
                    }
                    newline(sb, indent, level);
                    return sb.append(']').toString();
                }
                case OBJ: {
                    for (String n : v.notes) {
                        if (!notes.contains(n)) {
                            notes.add(n);
                        }
                    }
                    if (v.incomplete) {
                        notes.add("Some properties of an object in the JSON body could not be resolved and are missing.");
                    }
                    StringBuilder sb = new StringBuilder("{");
                    boolean first = true;
                    for (Map.Entry<String, Val> e : v.o.entrySet()) {
                        String j = toJson(e.getValue(), indent, level + 1, notes, dynamic);
                        if (j == null) {
                            continue;
                        }
                        if (!first) {
                            sb.append(',');
                        }
                        first = false;
                        newline(sb, indent, level + 1);
                        sb.append(quote(e.getKey(), false)).append(indent > 0 ? ": " : ":").append(j);
                    }
                    if (first) {
                        return "{}";
                    }
                    newline(sb, indent, level);
                    return sb.append('}').toString();
                }
                default:
                    return null;
            }
        }

        void newline(StringBuilder sb, int indent, int level) {
            if (indent > 0) {
                sb.append('\n');
                for (int i = 0; i < indent * level; i++) {
                    sb.append(' ');
                }
            }
        }

        /** JSON string literal; when {@code keepVars} the JMeter ${...} references inside stay untouched. */
        String quote(String s, boolean keepVars) {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (keepVars && ch == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                    int depth = 0;
                    int j = i + 1;
                    for (; j < s.length(); j++) {
                        if (s.charAt(j) == '{') {
                            depth++;
                        } else if (s.charAt(j) == '}') {
                            depth--;
                            if (depth == 0) {
                                break;
                            }
                        }
                    }
                    sb.append(s, i, Math.min(s.length(), j + 1));
                    i = j;
                    continue;
                }
                switch (ch) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    default:
                        if (ch < 0x20) {
                            sb.append(String.format("\\u%04x", (int) ch));
                        } else {
                            sb.append(ch);
                        }
                }
            }
            return sb.append('"').toString();
        }

        // ---------------------------------------------------------------- HTTP requests

        Val batch(JsParser.Call c, Env env) {
            List<Val> a = evalArgs(c.args, env);
            Val spec = a.isEmpty() ? Val.undef() : a.get(0);
            if (spec.k == Val.K.ARR) {
                Val out = Val.arr();
                for (Val item : spec.a) {
                    out.a.add(batchItem(item, c));
                }
                return out;
            }
            if (spec.k == Val.K.OBJ) {
                Val out = Val.obj();
                for (Map.Entry<String, Val> e : spec.o.entrySet()) {
                    out.o.put(e.getKey(), batchItem(e.getValue(), c));
                }
                return out;
            }
            model.warn("http.batch() on line " + c.line + " has a argument that could not be resolved; its requests were"
                    + " not imported.");
            return unknown(c.text);
        }

        Val batchItem(Val item, JsParser.Call c) {
            Val method = Val.str("GET");
            Val url = Val.undef();
            Val body = Val.undef();
            Val params = Val.undef();
            if (item.k == Val.K.ARR) {
                method = item.a.size() > 0 ? item.a.get(0) : method;
                url = item.a.size() > 1 ? item.a.get(1) : url;
                body = item.a.size() > 2 ? item.a.get(2) : body;
                params = item.a.size() > 3 ? item.a.get(3) : params;
            } else if (item.k == Val.K.OBJ) {
                method = item.o.containsKey("method") ? item.o.get("method") : method;
                url = item.o.containsKey("url") ? item.o.get("url") : url;
                body = item.o.containsKey("body") ? item.o.get("body") : body;
                params = item.o.containsKey("params") ? item.o.get("params") : params;
            } else {
                url = item;
            }
            Req r = buildRequest(method, url, body, params, c);
            r.warn("Part of http.batch(): k6 sends these requests in parallel, JMeter runs them one after another.");
            return respVal(r);
        }

        Val respVal(Req r) {
            Val v = new Val(Val.K.RESP);
            v.resp = r;
            return v;
        }

        Val http(String method, List<Val> a, JsParser.Call c) {
            Val m;
            Val url;
            Val body = Val.undef();
            Val params = Val.undef();
            String lower = method.toLowerCase(Locale.ROOT);
            if (lower.equals("request") || lower.equals("asyncrequest")) {
                m = a.size() > 0 ? a.get(0) : Val.undef();
                url = a.size() > 1 ? a.get(1) : Val.undef();
                body = a.size() > 2 ? a.get(2) : body;
                params = a.size() > 3 ? a.get(3) : params;
            } else {
                m = Val.str(lower.equals("del") ? "DELETE" : lower.toUpperCase(Locale.ROOT));
                url = a.size() > 0 ? a.get(0) : Val.undef();
                if (lower.equals("get") || lower.equals("head")) {
                    params = a.size() > 1 ? a.get(1) : params;
                } else {
                    body = a.size() > 1 ? a.get(1) : body;
                    params = a.size() > 2 ? a.get(2) : params;
                }
            }
            return respVal(buildRequest(m, url, body, params, c));
        }

        Req buildRequest(Val methodV, Val urlV, Val bodyV, Val paramsV, JsParser.Call c) {
            Req r = new Req();
            r.sourceLine = c.line;
            Set<String> notes = new LinkedHashSet<>();

            // ---- method
            String method;
            if (methodV.k == Val.K.STR) {
                method = methodV.s.toUpperCase(Locale.ROOT);
            } else {
                boolean hasBody = bodyV.k != Val.K.UNDEF && bodyV.k != Val.K.NULL;
                method = hasBody ? "POST" : "GET";
                r.warn("The HTTP method `" + shorten(c.args.isEmpty() ? "" : c.args.get(0).text) + "` is not known statically;"
                        + " " + method + " was assumed. Check this request.");
            }
            r.method = method;

            // ---- url
            collectNotes(urlV, notes);
            String url = urlV.k == Val.K.UNDEF ? "" : str(urlV);
            if (url.isEmpty()) {
                r.warn("The request URL could not be determined.");
            }

            // ---- params
            Map<String, Val> p = paramsV.k == Val.K.OBJ ? paramsV.o : new LinkedHashMap<String, Val>();
            if (paramsV.k == Val.K.OBJ) {
                collectNotesShallow(paramsV, notes);
            } else if (paramsV.isDyn()) {
                r.warn("The request options (headers, tags ...) could not be resolved: " + shorten(paramsV.s));
                collectNotes(paramsV, notes);
            }

            String authKind = p.containsKey("auth") && p.get("auth").k == Val.K.STR ? p.get("auth").s.toLowerCase(Locale.ROOT) : null;
            String basicHeader = null;
            Matcher um = URL_USERINFO.matcher(url);
            if (um.matches()) {
                String ui = um.group(2);
                url = um.group(1) + um.group(3);
                if (ui.contains("${")) {
                    r.warn("Credentials in the URL are dynamic and were not converted to an Authorization header.");
                } else if (authKind == null || authKind.equals("basic")) {
                    basicHeader = "Basic " + Base64.getEncoder().encodeToString(
                            (ui.contains(":") ? ui : ui + ":").getBytes(StandardCharsets.UTF_8));
                } else {
                    r.warn("'" + authKind + "' authentication (user '" + ui.split(":", 2)[0]
                            + "') is not converted; add an Authorization Manager in JMeter.");
                }
            } else if (authKind != null) {
                r.warn("auth: '" + authKind + "' was set but no credentials were found in the URL; no Authorization"
                        + " header was created.");
            }

            // ---- query string (kept raw, never duplicated)
            int hash = url.indexOf('#');
            if (hash >= 0) {
                url = url.substring(0, hash);
            }
            int q = url.indexOf('?');
            if (q >= 0) {
                r.query.addAll(Req.parseQuery(url.substring(q + 1)));
                url = url.substring(0, q);
            }
            r.url = url;

            // ---- headers
            Val headers = p.get("headers");
            if (headers != null && headers.k == Val.K.OBJ) {
                for (Map.Entry<String, Val> e : headers.o.entrySet()) {
                    collectNotes(e.getValue(), notes);
                    if (e.getValue().k == Val.K.UNDEF || e.getValue().k == Val.K.NULL) {
                        continue;
                    }
                    setHeader(r, e.getKey(), str(e.getValue()));
                }
                if (headers.incomplete) {
                    r.warn("Some headers could not be resolved and are missing.");
                    collectNotes(headers, notes);
                }
            } else if (headers != null && headers.k != Val.K.UNDEF && headers.k != Val.K.NULL) {
                r.warn("The headers `" + shorten(headers.s) + "` could not be resolved and are missing.");
                collectNotes(headers, notes);
            }
            if (basicHeader != null && findHeader(r, "Authorization") < 0) {
                r.headers.add(new String[] {"Authorization", basicHeader});
            }
            Val cookies = p.get("cookies");
            if (cookies != null && cookies.k == Val.K.OBJ && !cookies.o.isEmpty()) {
                StringBuilder ck = new StringBuilder();
                for (Map.Entry<String, Val> e : cookies.o.entrySet()) {
                    Val cv = e.getValue().k == Val.K.OBJ && e.getValue().o.containsKey("value") ? e.getValue().o.get("value") : e.getValue();
                    collectNotes(cv, notes);
                    ck.append(ck.length() > 0 ? "; " : "").append(e.getKey()).append('=').append(str(cv));
                }
                int idx = findHeader(r, "Cookie");
                if (idx >= 0) {
                    r.headers.get(idx)[1] = r.headers.get(idx)[1] + "; " + ck;
                } else {
                    r.headers.add(new String[] {"Cookie", ck.toString()});
                }
            }

            // ---- body
            String ct = null;
            int cti = findHeader(r, "Content-Type");
            if (cti >= 0) {
                ct = r.headers.get(cti)[1].toLowerCase(Locale.ROOT);
            }
            collectNotes(bodyV, notes);
            switch (bodyV.k) {
                case UNDEF: case NULL:
                    break;
                case OBJ: {
                    boolean files = false;
                    for (Map.Entry<String, Val> e : bodyV.o.entrySet()) {
                        Val v = e.getValue();
                        if (v.k == Val.K.FILE) {
                            files = true;
                            r.form.add(new String[] {e.getKey(), v.s});
                            r.warn("File upload '" + e.getKey() + "' (" + v.s + "): the file content is not part of the"
                                    + " script; select the file in the sampler's Files Upload tab.");
                        } else {
                            collectNotes(v, notes);
                            r.form.add(new String[] {e.getKey(), v.k == Val.K.UNDEF ? "" : str(v)});
                        }
                    }
                    if (bodyV.incomplete) {
                        r.warn("Some form fields could not be resolved and are missing.");
                    }
                    r.multipart = files || (ct != null && ct.startsWith("multipart/form-data"));
                    break;
                }
                case ARR:
                    r.warn("The request body is an array, which k6 does not send as-is; it was imported as text.");
                    r.body = str(bodyV);
                    break;
                case FN: case RESP: case FILE:
                    r.warn("The request body could not be resolved.");
                    break;
                default:
                    r.body = str(bodyV);
            }

            // ---- other options
            Val tags = p.get("tags");
            String name = null;
            if (tags != null && tags.k == Val.K.OBJ && tags.o.containsKey("name")) {
                collectNotes(tags.o.get("name"), notes);
                name = str(tags.o.get("name"));
            }
            for (String opt : new String[] {"redirects", "timeout"}) {
                if (p.containsKey(opt)) {
                    r.warn("Request option '" + opt + "' is not converted.");
                }
            }

            String path = r.parts()[3];
            r.name = name != null && !name.isEmpty() ? name : method + " " + (path.isEmpty() ? (r.url.isEmpty() ? "request" : r.url) : path);

            // ---- context: timers, conditionals, loops
            if (pendingThink > 0) {
                r.thinkTimeMs = pendingThink;
                pendingThink = 0;
            }
            for (String w : pendingWarn) {
                r.warn(w);
            }
            pendingWarn.clear();
            for (String cn : contextNotes) {
                r.warn("Request is " + cn + ".");
            }
            for (String n : notes) {
                r.warn(n);
            }
            GraphQl.detect(r);
            GraphQl.label(r);

            folders.peek().children.add(ImportModel.Node.request(r));
            return r;
        }

        int findHeader(Req r, String name) {
            for (int i = 0; i < r.headers.size(); i++) {
                if (r.headers.get(i)[0].equalsIgnoreCase(name)) {
                    return i;
                }
            }
            return -1;
        }

        void setHeader(Req r, String name, String value) {
            int i = findHeader(r, name);
            if (i >= 0) {
                r.headers.get(i)[1] = value;
            } else {
                r.headers.add(new String[] {name, value});
            }
        }

        void collectNotes(Val v, Set<String> out) {
            if (v == null) {
                return;
            }
            out.addAll(v.notes);
            if (v.k == Val.K.OBJ && v.o != null) {
                for (Val c : v.o.values()) {
                    out.addAll(c.notes);
                }
            } else if (v.k == Val.K.ARR && v.a != null) {
                for (Val c : v.a) {
                    collectNotes(c, out);
                }
            }
        }

        void collectNotesShallow(Val v, Set<String> out) {
            out.addAll(v.notes);
        }

        // ---------------------------------------------------------------- finishing

        void finish() {
            for (ImportModel.Node n : model.requests()) {
                Req r = n.req;
                StringBuilder sb = new StringBuilder("Imported from k6 script ").append(file);
                if (r.sourceLine > 0) {
                    sb.append(", line ").append(r.sourceLine);
                }
                if (!r.warnings.isEmpty()) {
                    sb.append("\nWARNINGS:");
                    for (String w : r.warnings) {
                        sb.append("\n- ").append(w);
                    }
                }
                r.comment = sb.toString();
            }
            for (String env : envSeen) {
                if (!model.variables.containsKey(env)) {
                    model.variables.put(env, "");
                    model.warn("__ENV." + env + " has no default value in the script; the JMeter variable ${" + env
                            + "} was added to User Defined Variables with an empty value - set it before running.");
                }
            }
            if (model.requests().isEmpty()) {
                model.warn("No HTTP requests were found in this script (looked for http.get / post / put / patch / del /"
                        + " head / options / request / batch).");
            }
        }
    }
}
