package com.localtools.jmeter.importer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Converts a Locust file (.py) into an {@link ImportModel}. The file is parsed with {@link PyParser} and
 * statically evaluated - no Python is ever executed. Values that only exist at run time stay JMeter variables and
 * are reported as warnings on the request that uses them.
 */
final class LocustConverter {

    private static final int MAX_DEPTH = 12;
    private static final int MAX_UNROLL = 20;
    private static final Set<String> USER_BASES = new HashSet<>(Arrays.asList("HttpUser", "FastHttpUser", "User",
            "HttpLocust", "FastHttpLocust", "Locust"));
    private static final Set<String> TASKSET_BASES = new HashSet<>(Arrays.asList("TaskSet", "SequentialTaskSet",
            "TaskSequence"));
    private static final Set<String> CLIENT_METHODS = new HashSet<>(Arrays.asList("get", "post", "put", "patch", "delete",
            "head", "options", "request"));

    private LocustConverter() {
    }

    static ImportModel convert(String source, String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "Locust Import - " + fileName;
        m.type = Importer.Type.LOCUST;
        PyParser.Program prog = PyParser.parse(source);
        for (String err : prog.errors) {
            m.warn("Part of the file could not be parsed and was skipped (" + err + ").");
        }
        new Run(m, fileName).run(prog);
        return m;
    }

    private static final class ClassInfo {
        String name;
        PyParser.ClassDef def;
        final List<String> bases = new ArrayList<>();
        final Map<String, PyParser.FuncDef> methods = new LinkedHashMap<>();
        final Map<String, PyParser.N> attrs = new LinkedHashMap<>();
        boolean referenced;                     // used in another class' tasks list
    }

    private static final class ClientState {
        Val baseUrl;
        final Map<String, Val> headers = new LinkedHashMap<>();
        Val auth;
    }

    private static final class Frame {
        boolean returned;
        Val value;
    }

    private static final class Run {
        final ImportModel model;
        final String file;
        final Env global = new Env(null);
        final Map<String, String> modules = new HashMap<>();          // local name -> dotted target
        final Map<String, ClassInfo> classes = new LinkedHashMap<>();
        final List<ImportModel.Node> stack = new ArrayList<>();
        final List<String> contextNotes = new ArrayList<>();
        final Set<String> envSeen = new LinkedHashSet<>();
        ClientState client = new ClientState();
        long pendingThink;
        final List<String> pendingWarn = new ArrayList<>();
        int depth;
        int randomCounter;
        boolean hostWarned;
        boolean taskNote;

        Run(ImportModel model, String file) {
            this.model = model;
            this.file = file;
            stack.add(model.root);
        }

        ImportModel.Node cur() {
            return stack.get(stack.size() - 1);
        }

        // ------------------------------------------------------------ program

        void run(PyParser.Program prog) {
            for (PyParser.S s : prog.body) {
                try {
                    topLevel(s);
                } catch (RuntimeException | StackOverflowError e) {
                    model.warn("Line " + s.line + ": statement could not be evaluated (" + e.getClass().getSimpleName() + ").");
                }
            }
            for (ClassInfo c : classes.values()) {
                for (PyParser.N v : c.attrs.values()) {
                    markReferenced(v);
                }
            }
            for (ClassInfo c : classes.values()) {
                if (isLocustClass(c) && !c.referenced && !isTaskSet(c)) {
                    runUser(c);
                }
            }
            for (ClassInfo c : classes.values()) {
                if (isTaskSet(c) && !c.referenced && !visitedClasses.contains(c.name)) {
                    model.warn("TaskSet '" + c.name + "' is not referenced by any User class; it is imported on its own.");
                    client = new ClientState();
                    ImportModel.Node f = ImportModel.Node.folder(c.name);
                    cur().children.add(f);
                    stack.add(f);
                    try {
                        runTaskSet(c, newSelf(c));
                    } finally {
                        stack.remove(stack.size() - 1);
                    }
                }
            }
            if (pendingThink > 0) {
                model.warn("A trailing sleep of " + Val.fmt(pendingThink / 1000.0) + " s at the end of a task was not converted"
                        + " (a JMeter timer only delays the request it belongs to).");
            }
            for (String w : pendingWarn) {
                model.warn(w);
            }
            finish();
        }

        final Set<String> visitedClasses = new HashSet<>();

        void markReferenced(PyParser.N v) {
            PyParser.visit(v, n -> {
                if (n instanceof PyParser.Name && classes.containsKey(((PyParser.Name) n).id)) {
                    classes.get(((PyParser.Name) n).id).referenced = true;
                }
            });
        }

        void topLevel(PyParser.S s) {
            if (s instanceof PyParser.Imp) {
                imp((PyParser.Imp) s);
            } else if (s instanceof PyParser.FuncDef) {
                PyParser.FuncDef f = (PyParser.FuncDef) s;
                global.set(f.name, fnVal(f, global));
            } else if (s instanceof PyParser.ClassDef) {
                PyParser.ClassDef cd = (PyParser.ClassDef) s;
                ClassInfo ci = new ClassInfo();
                ci.name = cd.name;
                ci.def = cd;
                for (PyParser.N b : cd.bases) {
                    ci.bases.add(lastName(b));
                }
                for (PyParser.S st : cd.body) {
                    if (st instanceof PyParser.FuncDef) {
                        ci.methods.put(((PyParser.FuncDef) st).name, (PyParser.FuncDef) st);
                    } else if (st instanceof PyParser.Assign && ((PyParser.Assign) st).targets.size() == 1
                            && ((PyParser.Assign) st).targets.get(0) instanceof PyParser.Name) {
                        ci.attrs.put(((PyParser.Name) ((PyParser.Assign) st).targets.get(0)).id, ((PyParser.Assign) st).value);
                    }
                }
                classes.put(ci.name, ci);
            } else if (s instanceof PyParser.Assign || s instanceof PyParser.ExprS) {
                Frame fr = new Frame();
                exec(s, global, fr);
            } else if (s instanceof PyParser.If || s instanceof PyParser.Try || s instanceof PyParser.For) {
                Frame fr = new Frame();
                exec(s, global, fr);
            }
        }

        String lastName(PyParser.N n) {
            if (n instanceof PyParser.Name) {
                return ((PyParser.Name) n).id;
            }
            if (n instanceof PyParser.Attr) {
                return ((PyParser.Attr) n).name;
            }
            return n.text;
        }

        void imp(PyParser.Imp i) {
            for (String[] n : i.names) {
                if (i.from) {
                    modules.put(n[1], i.module + "." + n[0]);
                } else {
                    modules.put(n[1], n[0]);
                }
            }
        }

        boolean inherits(ClassInfo c, Set<String> targets, int guard) {
            if (guard > 10) {
                return false;
            }
            for (String b : c.bases) {
                if (targets.contains(b)) {
                    return true;
                }
                ClassInfo parent = classes.get(b);
                if (parent != null && inherits(parent, targets, guard + 1)) {
                    return true;
                }
            }
            return false;
        }

        boolean isTaskSet(ClassInfo c) {
            return inherits(c, TASKSET_BASES, 0);
        }

        boolean isLocustClass(ClassInfo c) {
            return inherits(c, USER_BASES, 0) || isTaskSet(c) || hasTaskMethods(c);
        }

        boolean hasTaskMethods(ClassInfo c) {
            for (PyParser.FuncDef f : c.methods.values()) {
                if (taskWeight(f) != null) {
                    return true;
                }
            }
            return false;
        }

        /** Weight of a @task method, or null when the method is not a task. */
        Integer taskWeight(PyParser.FuncDef f) {
            for (PyParser.N d : f.decorators) {
                PyParser.N base = d instanceof PyParser.Call ? ((PyParser.Call) d).fn : d;
                if ("task".equals(lastName(base)) || "seq_task".equals(lastName(base))) {
                    if (d instanceof PyParser.Call && !((PyParser.Call) d).args.isEmpty()
                            && ((PyParser.Call) d).args.get(0) instanceof PyParser.Num) {
                        return (int) ((PyParser.Num) ((PyParser.Call) d).args.get(0)).v;
                    }
                    return 1;
                }
            }
            return null;
        }

        /** Looks a method up in the class and its base classes defined in the file. */
        PyParser.FuncDef findMethod(ClassInfo c, String name, int guard) {
            if (c == null || guard > 10) {
                return null;
            }
            PyParser.FuncDef f = c.methods.get(name);
            if (f != null) {
                return f;
            }
            for (String b : c.bases) {
                f = findMethod(classes.get(b), name, guard + 1);
                if (f != null) {
                    return f;
                }
            }
            return null;
        }

        PyParser.N findAttr(ClassInfo c, String name, int guard) {
            if (c == null || guard > 10) {
                return null;
            }
            if (c.attrs.containsKey(name)) {
                return c.attrs.get(name);
            }
            for (String b : c.bases) {
                PyParser.N n = findAttr(classes.get(b), name, guard + 1);
                if (n != null) {
                    return n;
                }
            }
            return null;
        }

        // ------------------------------------------------------------ users and tasks

        Val newSelf(ClassInfo c) {
            Val self = Val.obj();
            self.origin = "self:" + c.name;
            self.ref = c;
            return self;
        }

        void runUser(ClassInfo c) {
            visitedClasses.add(c.name);
            client = new ClientState();
            Env probe = new Env(global);
            PyParser.N host = findAttr(c, "host", 0);
            if (host != null) {
                client.baseUrl = eval(host, probe);
            }
            ImportModel.Node folder = ImportModel.Node.folder(c.name);
            stack.add(folder);
            try {
                runTaskSet(c, newSelf(c));
            } finally {
                stack.remove(stack.size() - 1);
            }
            if (!folder.children.isEmpty()) {
                cur().children.add(folder);
            }
        }

        void runTaskSet(ClassInfo c, Val self) {
            visitedClasses.add(c.name);
            long waitMs = waitMillis(c);
            PyParser.FuncDef onStart = findMethod(c, "on_start", 0);
            if (onStart != null) {
                ImportModel.Node f = ImportModel.Node.folder("on_start");
                stack.add(f);
                try {
                    runMethod("on_start", onStart, self, 0);
                } finally {
                    stack.remove(stack.size() - 1);
                }
                if (!f.children.isEmpty()) {
                    cur().children.add(f);
                }
            }
            List<Object[]> tasks = new ArrayList<>();               // {name, FuncDef|ClassInfo, weight}
            for (PyParser.FuncDef f : orderedMethods(c)) {
                Integer w = taskWeight(f);
                if (w != null) {
                    tasks.add(new Object[] {f.name, f, w});
                }
            }
            PyParser.N list = findAttr(c, "tasks", 0);
            if (list != null) {
                collectTaskList(list, tasks);
            }
            if (tasks.size() > 1 && !taskNote) {
                taskNote = true;
                model.warn("Locust picks tasks at random by weight; JMeter has no direct equivalent, so tasks are imported"
                        + " one after another in definition order (weights are ignored).");
            }
            for (Object[] t : tasks) {
                ImportModel.Node f = ImportModel.Node.folder((String) t[0]);
                stack.add(f);
                pendingThink += waitMs;
                try {
                    if (t[1] instanceof PyParser.FuncDef) {
                        runMethod((String) t[0], (PyParser.FuncDef) t[1], self, 0);
                    } else if (t[1] instanceof ClassInfo) {
                        ClassInfo nested = (ClassInfo) t[1];
                        if (depth < MAX_DEPTH && !visitedClasses.contains(nested.name)) {
                            depth++;
                            try {
                                runTaskSet(nested, newSelf(nested));
                            } finally {
                                depth--;
                            }
                        }
                    }
                } finally {
                    stack.remove(stack.size() - 1);
                }
                if (!f.children.isEmpty()) {
                    cur().children.add(f);
                }
            }
            PyParser.FuncDef onStop = findMethod(c, "on_stop", 0);
            if (onStop != null) {
                ImportModel.Node f = ImportModel.Node.folder("on_stop");
                stack.add(f);
                try {
                    runMethod("on_stop", onStop, self, 0);
                } finally {
                    stack.remove(stack.size() - 1);
                }
                if (!f.children.isEmpty()) {
                    cur().children.add(f);
                }
            }
        }

        List<PyParser.FuncDef> orderedMethods(ClassInfo c) {
            List<PyParser.FuncDef> out = new ArrayList<>();
            for (String b : c.bases) {
                ClassInfo p = classes.get(b);
                if (p != null) {
                    for (PyParser.FuncDef f : orderedMethods(p)) {
                        if (!c.methods.containsKey(f.name)) {
                            out.add(f);
                        }
                    }
                }
            }
            out.addAll(c.methods.values());
            return out;
        }

        void collectTaskList(PyParser.N list, List<Object[]> tasks) {
            List<PyParser.N> items = new ArrayList<>();
            if (list instanceof PyParser.Seq) {
                items.addAll(((PyParser.Seq) list).items);
            } else if (list instanceof PyParser.Dict) {
                for (PyParser.N k : ((PyParser.Dict) list).keys) {
                    if (k != null) {
                        items.add(k);
                    }
                }
            }
            for (PyParser.N it : items) {
                if (it instanceof PyParser.Name) {
                    String id = ((PyParser.Name) it).id;
                    if (classes.containsKey(id)) {
                        tasks.add(new Object[] {id, classes.get(id), 1});
                        continue;
                    }
                    Val v = global.get(id);
                    if (v != null && v.k == Val.K.FN && v.ref instanceof PyParser.FuncDef) {
                        tasks.add(new Object[] {id, v.ref, 1});
                        continue;
                    }
                }
                model.warn("Entry `" + it.text + "` of the tasks list could not be resolved and was not imported.");
            }
        }

        long waitMillis(ClassInfo c) {
            PyParser.N w = findAttr(c, "wait_time", 0);
            if (w == null) {
                return 0;
            }
            if (w instanceof PyParser.Call) {
                String fn = lastName(((PyParser.Call) w).fn);
                List<PyParser.N> a = ((PyParser.Call) w).args;
                if (fn.equals("between") && a.size() >= 2 && a.get(0) instanceof PyParser.Num && a.get(1) instanceof PyParser.Num) {
                    double lo = ((PyParser.Num) a.get(0)).v;
                    double hi = ((PyParser.Num) a.get(1)).v;
                    model.warn("wait_time between(" + Val.fmt(lo) + ", " + Val.fmt(hi) + ") is imported as a constant timer of "
                            + Val.fmt((lo + hi) / 2) + " s before each task (Locust waits a random time in that range).");
                    return Math.round((lo + hi) / 2 * 1000);
                }
                if (fn.equals("constant") && a.size() == 1 && a.get(0) instanceof PyParser.Num) {
                    return Math.round(((PyParser.Num) a.get(0)).v * 1000);
                }
            }
            model.warn("wait_time `" + shorten(w.text) + "` is not converted.");
            return 0;
        }

        void runMethod(String name, PyParser.FuncDef f, Val self, int guard) {
            Env env = new Env(global);
            if (!f.params.isEmpty()) {
                env.set(f.params.get(0), self);
            }
            for (int i = 1; i < f.params.size(); i++) {
                Val d = Val.dyn("${" + sanitize(f.params.get(i)) + "}", false);
                d.notes.add("Parameter '" + f.params.get(i) + "' of " + name + "() is only known at run time - mapped to ${"
                        + sanitize(f.params.get(i)) + "}.");
                env.set(f.params.get(i), d);
            }
            Frame fr = new Frame();
            execBlock(f.body, env, fr);
        }

        // ------------------------------------------------------------ statements

        void execBlock(List<PyParser.S> body, Env env, Frame fr) {
            for (PyParser.S s : body) {
                exec(s, env, fr);
                if (fr.returned) {
                    return;
                }
            }
        }

        void exec(PyParser.S s, Env env, Frame fr) {
            if (s == null || fr.returned) {
                return;
            }
            if (s instanceof PyParser.Assign) {
                assign((PyParser.Assign) s, env);
            } else if (s instanceof PyParser.ExprS) {
                eval(((PyParser.ExprS) s).e, env);
            } else if (s instanceof PyParser.If) {
                PyParser.If i = (PyParser.If) s;
                Boolean c = truthy(eval(i.cond, env));
                if (c != null) {
                    execBlock(c ? i.then : i.otherwise, env, fr);
                    return;
                }
                contextNotes.add("inside an if/else whose condition `" + shorten(i.cond.text)
                        + "` is not known statically (both branches are imported)");
                try {
                    Frame a = new Frame();
                    execBlock(i.then, env, a);
                    Frame b = new Frame();
                    execBlock(i.otherwise, env, b);
                } finally {
                    contextNotes.remove(contextNotes.size() - 1);
                }
            } else if (s instanceof PyParser.For) {
                forLoop((PyParser.For) s, env, fr);
            } else if (s instanceof PyParser.While) {
                PyParser.While w = (PyParser.While) s;
                contextNotes.add("inside a while loop (the loop body is imported once)");
                try {
                    execBlock(w.body, env, new Frame());
                } finally {
                    contextNotes.remove(contextNotes.size() - 1);
                }
            } else if (s instanceof PyParser.With) {
                PyParser.With w = (PyParser.With) s;
                for (int i = 0; i < w.items.size(); i++) {
                    Val v = eval(w.items.get(i), env);
                    PyParser.N nm = w.names.get(i);
                    if (nm instanceof PyParser.Name) {
                        env.set(((PyParser.Name) nm).id, v);
                    }
                    if (v.k == Val.K.RESP) {
                        validation(w, v.resp);
                    }
                }
                execBlock(w.body, env, fr);
            } else if (s instanceof PyParser.Try) {
                PyParser.Try t = (PyParser.Try) s;
                execBlock(t.body, env, fr);
                for (List<PyParser.S> h : t.handlers) {
                    execBlock(h, env, new Frame());
                }
                execBlock(t.orelse, env, new Frame());
                execBlock(t.fin, env, new Frame());
            } else if (s instanceof PyParser.Return) {
                PyParser.Return r = (PyParser.Return) s;
                fr.value = r.e == null ? Val.nul() : eval(r.e, env);
                fr.returned = true;
            } else if (s instanceof PyParser.FuncDef) {
                PyParser.FuncDef f = (PyParser.FuncDef) s;
                env.set(f.name, fnVal(f, env));
            } else if (s instanceof PyParser.Imp) {
                imp((PyParser.Imp) s);
            }
        }

        void assign(PyParser.Assign a, Env env) {
            Val v = eval(a.value, env);
            for (PyParser.N t : a.targets) {
                String op = a.op;
                if (!op.equals("=")) {
                    Val old = eval(t, env);
                    String bop = op.substring(0, op.length() - 1);
                    v = binary(bop, old, v, a.value);
                }
                bind(t, v, env);
            }
        }

        void bind(PyParser.N target, Val v, Env env) {
            if (target instanceof PyParser.Name) {
                String name = ((PyParser.Name) target).id;
                env.assign(name, nameIfUnknown(v, name));
            } else if (target instanceof PyParser.Seq) {
                List<PyParser.N> items = ((PyParser.Seq) target).items;
                for (int i = 0; i < items.size(); i++) {
                    Val part = v.k == Val.K.ARR && i < v.a.size() ? v.a.get(i) : unknown(items.get(i).text);
                    bind(items.get(i), part, env);
                }
            } else if (target instanceof PyParser.Attr) {
                PyParser.Attr at = (PyParser.Attr) target;
                String d = normalized(at, env);
                if (d != null && d.equals("client.auth")) {
                    client.auth = v;
                    return;
                }
                if (d != null && d.equals("client.base_url")) {
                    client.baseUrl = v;
                    return;
                }
                Val o = eval(at.obj, env);
                if (o.k == Val.K.OBJ) {
                    o.o.put(at.name, nameIfUnknown(v, at.name));
                }
            } else if (target instanceof PyParser.Sub) {
                PyParser.Sub sub = (PyParser.Sub) target;
                String d = normalized(sub.obj, env);
                if (d != null && d.equals("client.headers")) {
                    Val k = eval(sub.idx, env);
                    if (k.k == Val.K.STR) {
                        client.headers.put(k.s, v);
                    }
                    return;
                }
                Val o = eval(sub.obj, env);
                Val k = eval(sub.idx, env);
                if (o.k == Val.K.OBJ && (k.k == Val.K.STR || k.k == Val.K.NUM)) {
                    o.o.put(k.s, v);
                } else if (o.k == Val.K.OBJ) {
                    o.incomplete = true;
                }
            }
        }

        void forLoop(PyParser.For f, Env env, Frame fr) {
            Val it = eval(f.iter, env);
            List<Val> items = null;
            if (it.k == Val.K.ARR) {
                items = it.a;
            } else if (it.k == Val.K.OBJ) {
                items = new ArrayList<>();
                for (String k : it.o.keySet()) {
                    items.add(Val.str(k));
                }
            }
            if (items != null && items.size() <= MAX_UNROLL) {
                for (Val item : items) {
                    bind(f.target, item, env);
                    execBlock(f.body, env, fr);
                    if (fr.returned) {
                        return;
                    }
                }
                return;
            }
            bind(f.target, loopVar(f.target), env);
            contextNotes.add("inside a for loop (the loop body is imported once)");
            try {
                execBlock(f.body, env, new Frame());
            } finally {
                contextNotes.remove(contextNotes.size() - 1);
            }
        }

        Val loopVar(PyParser.N target) {
            String name = target instanceof PyParser.Name ? ((PyParser.Name) target).id : "item";
            Val d = Val.dyn("${" + sanitize(name) + "}", false);
            d.notes.add("Loop variable '" + name + "' takes several values at run time - mapped to ${" + sanitize(name) + "}.");
            return d;
        }

        /** Looks for `if response.status_code != 200: response.failure(...)` style validation. */
        void validation(PyParser.With w, Req r) {
            Set<Integer> codes = new TreeSet<>();
            boolean[] customFailure = new boolean[1];
            PyParser.visit(w.body, n -> {
                if (n instanceof PyParser.Call && ((PyParser.Call) n).fn instanceof PyParser.Attr
                        && ((PyParser.Attr) ((PyParser.Call) n).fn).name.equals("failure")) {
                    customFailure[0] = true;
                }
            });
            for (PyParser.S s : w.body) {
                PyParser.visit(s, n -> { });
                if (s instanceof PyParser.If) {
                    collectCodes((PyParser.If) s, codes);
                }
            }
            if (codes.size() == 1) {
                r.expectedStatus = codes.iterator().next();
            } else if (codes.size() > 1) {
                r.warn("The response validation accepts several status codes " + codes + "; no Response Code assertion was created.");
            } else if (customFailure[0]) {
                r.warn("Custom response validation (catch_response / failure()) was not converted.");
            }
        }

        void collectCodes(PyParser.If i, Set<Integer> codes) {
            if (i.cond instanceof PyParser.Bin) {
                PyParser.Bin b = (PyParser.Bin) i.cond;
                PyParser.N lhs = b.l;
                PyParser.N rhs = b.r;
                if (lhs instanceof PyParser.Attr && ((PyParser.Attr) lhs).name.equals("status_code") && rhs instanceof PyParser.Num) {
                    int code = (int) ((PyParser.Num) rhs).v;
                    if (b.op.equals("!=") && callsAttr(i.then, "failure")) {
                        codes.add(code);
                    } else if (b.op.equals("==") && (callsAttr(i.then, "success") || callsAttr(i.otherwise, "failure"))) {
                        codes.add(code);
                    }
                }
            }
            for (PyParser.S o : i.otherwise) {
                if (o instanceof PyParser.If) {
                    collectCodes((PyParser.If) o, codes);
                }
            }
        }

        boolean callsAttr(List<PyParser.S> body, String name) {
            boolean[] found = new boolean[1];
            PyParser.visit(body, n -> {
                if (n instanceof PyParser.Call && ((PyParser.Call) n).fn instanceof PyParser.Attr
                        && ((PyParser.Attr) ((PyParser.Call) n).fn).name.equals(name)) {
                    found[0] = true;
                }
            });
            return found[0];
        }

        // ------------------------------------------------------------ values

        Val fnVal(PyParser.FuncDef f, Env closure) {
            Val v = new Val(Val.K.FN);
            v.ref = f;
            v.closure = closure;
            return v;
        }

        static String sanitize(String origin) {
            String n = origin.replaceAll("[^A-Za-z0-9_.]+", "_").replaceAll("^_+|_+$", "");
            if (n.length() > 40) {
                n = n.substring(0, 40).replaceAll("_+$", "");
            }
            return n.isEmpty() ? "value" : n;
        }

        static String shorten(String s) {
            String t = s.replaceAll("\\s+", " ").trim();
            return t.length() > 70 ? t.substring(0, 67) + "..." : t;
        }

        Val unknown(String origin) {
            String name = sanitize(origin);
            Val v = Val.dyn("${" + name + "}", false);
            v.autoName = true;
            v.origin = origin;
            v.notes.add("`" + shorten(origin) + "` is computed at run time and cannot be resolved without running the"
                    + " script - mapped to ${" + name + "}.");
            return v;
        }

        Val nameIfUnknown(Val v, String name) {
            if (v.k == Val.K.DYN && v.autoName) {
                String varName = sanitize(name);
                if (v.resp != null && v.jsonPath != null && !v.jsonPath.equals("$")) {
                    boolean dup = false;
                    for (String[] ex : v.resp.jsonExtractors) {
                        if (ex[0].equals(varName) && ex[1].equals(v.jsonPath)) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        v.resp.jsonExtractors.add(new String[] {varName, v.jsonPath, "NOT_FOUND", "1"});
                    }
                    Val r = Val.dyn("${" + varName + "}", v.quoted);
                    r.resp = v.resp;
                    r.jsonPath = v.jsonPath;
                    r.notes.add("`" + name + "` = `" + shorten(v.origin) + "` mapped to ${" + varName
                            + "} (JSON Extractor `" + v.jsonPath + "` added to " + v.resp.name + ").");
                    return r;
                }
                Val r = Val.dyn("${" + varName + "}", v.quoted);
                r.resp = v.resp;
                r.jsonPath = v.jsonPath;
                r.notes.add("`" + name + "` = `" + shorten(v.origin) + "` is computed at run time - mapped to ${"
                        + varName + "}; create it with an extractor, CSV Data Set or User Defined Variable.");
                return r;
            }
            return v;
        }

        Val derived(String expr, Val from, boolean quoted) {
            Val v = Val.dyn(expr, quoted);
            v.notes.addAll(from.notes);
            return v;
        }

        String str(Val v) {
            switch (v.k) {
                case STR: case NUM: case DYN:
                    return v.s;
                case BOOL:
                    return v.b ? "True" : "False";
                case NULL:
                    return "None";
                case UNDEF:
                    return "";
                case ARR: {
                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 0; i < v.a.size(); i++) {
                        Val x = v.a.get(i);
                        sb.append(i > 0 ? ", " : "").append(x.k == Val.K.STR ? "'" + x.s + "'" : str(x));
                    }
                    return sb.append(']').toString();
                }
                case OBJ:
                    return "{...}";
                default:
                    return "";
            }
        }

        Boolean truthy(Val v) {
            switch (v.k) {
                case STR:
                    return !v.s.isEmpty();
                case NUM:
                    return v.n != 0;
                case BOOL:
                    return v.b;
                case NULL: case UNDEF:
                    return false;
                case ARR:
                    return !v.a.isEmpty();
                case OBJ:
                    return v.incomplete ? null : !v.o.isEmpty();
                case DYN:
                    return null;
                default:
                    return true;
            }
        }

        Val concat(Val a, Val b) {
            if (!a.isDyn() && !b.isDyn()) {
                return Val.str(str(a) + str(b));
            }
            Val r = Val.dyn(str(a) + str(b), true);
            r.notes.addAll(a.notes);
            for (String n : b.notes) {
                if (!r.notes.contains(n)) {
                    r.notes.add(n);
                }
            }
            return r;
        }

        Val eval(PyParser.N n, Env env) {
            if (n == null) {
                return Val.undef();
            }
            if (n instanceof PyParser.Str) {
                return Val.str(((PyParser.Str) n).v);
            }
            if (n instanceof PyParser.Num) {
                PyParser.Num x = (PyParser.Num) n;
                return Double.isNaN(x.v) ? unknown(n.text) : Val.num(x.isInt && x.raw.matches("[0-9]+") ? x.raw : Val.fmt(x.v), x.v);
            }
            if (n instanceof PyParser.Const) {
                String c = ((PyParser.Const) n).name;
                return c.equals("None") ? Val.nul() : Val.bool(c.equals("True"));
            }
            if (n instanceof PyParser.Name) {
                String id = ((PyParser.Name) n).id;
                Val v = env.get(id);
                if (v != null) {
                    return v;
                }
                return unknown(id);
            }
            if (n instanceof PyParser.FStr) {
                return fstring((PyParser.FStr) n, env);
            }
            if (n instanceof PyParser.Attr) {
                return attr((PyParser.Attr) n, env);
            }
            if (n instanceof PyParser.Sub) {
                return subscript((PyParser.Sub) n, env);
            }
            if (n instanceof PyParser.Call) {
                return call((PyParser.Call) n, env);
            }
            if (n instanceof PyParser.Dict) {
                Val d = Val.obj();
                PyParser.Dict dn = (PyParser.Dict) n;
                for (int i = 0; i < dn.keys.size(); i++) {
                    if (dn.keys.get(i) == null) {
                        Val sp = eval(dn.values.get(i), env);
                        if (sp.k == Val.K.OBJ) {
                            d.o.putAll(sp.o);
                            d.incomplete |= sp.incomplete;
                        } else {
                            d.incomplete = true;
                            d.notes.addAll(sp.notes);
                        }
                        continue;
                    }
                    Val k = eval(dn.keys.get(i), env);
                    Val v = eval(dn.values.get(i), env);
                    if (k.k == Val.K.STR || k.k == Val.K.NUM) {
                        d.o.put(k.s, v);
                    } else {
                        d.incomplete = true;
                        d.notes.add("A dictionary key `" + shorten(dn.keys.get(i).text) + "` could not be resolved.");
                    }
                }
                return d;
            }
            if (n instanceof PyParser.Seq) {
                Val a = Val.arr();
                for (PyParser.N it : ((PyParser.Seq) n).items) {
                    if (it instanceof PyParser.Star) {
                        Val sp = eval(((PyParser.Star) it).e, env);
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
            if (n instanceof PyParser.Bin) {
                PyParser.Bin b = (PyParser.Bin) n;
                if (b.op.equals(":=")) {
                    Val v = eval(b.r, env);
                    if (b.l instanceof PyParser.Name) {
                        env.assign(((PyParser.Name) b.l).id, v);
                    }
                    return v;
                }
                if (b.op.equals("and") || b.op.equals("or")) {
                    Val l = eval(b.l, env);
                    Boolean t = truthy(l);
                    if (t == null) {
                        return l;
                    }
                    return (b.op.equals("or") == t) ? l : eval(b.r, env);
                }
                return binary(b.op, eval(b.l, env), eval(b.r, env), n);
            }
            if (n instanceof PyParser.Un) {
                PyParser.Un u = (PyParser.Un) n;
                Val v = eval(u.e, env);
                if (u.op.equals("not")) {
                    Boolean t = truthy(v);
                    return t == null ? unknown(n.text) : Val.bool(!t);
                }
                if (u.op.equals("-") && v.k == Val.K.NUM) {
                    return Val.num(-v.n);
                }
                return u.op.equals("+") ? v : unknown(n.text);
            }
            if (n instanceof PyParser.IfExp) {
                PyParser.IfExp c = (PyParser.IfExp) n;
                Boolean t = truthy(eval(c.c, env));
                if (t == null) {
                    Val first = eval(c.a, env);
                    Val copy = Val.dyn(first.s, first.quoted);
                    copy.notes.addAll(first.notes);
                    copy.notes.add("Conditional expression `" + shorten(n.text) + "`: the condition is not known statically, the"
                            + " first value was used.");
                    return first.isDyn() ? copy : withNote(first, copy.notes.get(copy.notes.size() - 1));
                }
                return eval(t ? c.a : c.b, env);
            }
            if (n instanceof PyParser.Lambda) {
                return unknown(n.text);
            }
            return unknown(n.text);
        }

        Val withNote(Val v, String note) {
            if (v.k == Val.K.STR) {
                Val d = Val.dyn(v.s, true);
                d.notes.add(note);
                return d;
            }
            v.notes.add(note);
            return v;
        }

        Val fstring(PyParser.FStr f, Env env) {
            Val acc = Val.str("");
            for (Object part : f.parts) {
                if (part instanceof String) {
                    acc = concat(acc, Val.str((String) part));
                    continue;
                }
                PyParser.FPart fp = (PyParser.FPart) part;
                Val v = eval(fp.expr, env);
                if (fp.spec != null && !fp.spec.isEmpty() && !v.isDyn()) {
                    String formatted = formatSpec(v, fp.spec);
                    v = formatted == null ? unknown(fp.expr.text) : Val.str(formatted);
                } else if ("r".equals(fp.conv) && v.k == Val.K.STR) {
                    v = Val.str("'" + v.s + "'");
                }
                acc = concat(acc, v);
            }
            return acc;
        }

        String formatSpec(Val v, String spec) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([<>^]?)(0?)(\\d*)(?:\\.(\\d+))?([dfs]?)$").matcher(spec);
            if (!m.matches()) {
                return null;
            }
            String width = m.group(3);
            String prec = m.group(4);
            String type = m.group(5);
            String out;
            if (v.k == Val.K.NUM && (type.equals("f") || prec != null)) {
                out = String.format(Locale.ROOT, "%." + (prec == null ? "6" : prec) + "f", v.n);
            } else if (v.k == Val.K.NUM && (type.equals("d") || type.isEmpty())) {
                out = v.s;
            } else {
                out = str(v);
            }
            if (!width.isEmpty()) {
                int w = Integer.parseInt(width);
                boolean zero = m.group(2).equals("0");
                boolean left = m.group(1).equals("<") || (m.group(1).isEmpty() && v.k == Val.K.STR);
                StringBuilder sb = new StringBuilder();
                for (int i = out.length(); i < w; i++) {
                    sb.append(zero && v.k == Val.K.NUM ? '0' : ' ');
                }
                out = left ? out + sb : sb + out;
            }
            return out;
        }

        Val attr(PyParser.Attr a, Env env) {
            String d = normalized(a, env);
            if (d != null) {
                if (d.equals("client.base_url") && client.baseUrl != null) {
                    return client.baseUrl;
                }
                if (d.equals("client.base_url")) {
                    return unknown("self.client.base_url");
                }
            }
            Val o = eval(a.obj, env);
            if (o.k == Val.K.OBJ) {
                Val v = o.o.get(a.name);
                if (v != null) {
                    return v;
                }
                if (o.ref instanceof ClassInfo) {
                    PyParser.N cls = findAttr((ClassInfo) o.ref, a.name, 0);
                    if (cls != null) {
                        return eval(cls, global);
                    }
                }
                return o.incomplete || o.ref != null ? unknown(a.text) : Val.undef();
            }
            Val u = unknown(a.text);
            u.notes.addAll(0, o.notes);
            return u;
        }

        Val subscript(PyParser.Sub s, Env env) {
            Val o = eval(s.obj, env);
            Val k = eval(s.idx, env);
            if (o.k == Val.K.OBJ && (k.k == Val.K.STR || k.k == Val.K.NUM)) {
                Val v = o.o.get(k.s);
                if (v != null) {
                    return v;
                }
            }
            if (o.k == Val.K.ARR && k.k == Val.K.NUM) {
                int i = (int) k.n;
                if (i < 0) {
                    i += o.a.size();
                }
                if (i >= 0 && i < o.a.size()) {
                    return o.a.get(i);
                }
            }
            Val u = unknown(s.text);
            if (o.k == Val.K.DYN && o.resp != null && o.jsonPath != null && (k.k == Val.K.STR || k.k == Val.K.NUM)) {
                u.resp = o.resp;
                if (k.k == Val.K.NUM) {
                    u.jsonPath = o.jsonPath + "[" + k.s + "]";
                } else if (k.s.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    u.jsonPath = o.jsonPath + "." + k.s;
                } else {
                    u.jsonPath = o.jsonPath + "['" + k.s.replace("'", "\\'") + "']";
                }
            }
            u.notes.addAll(0, o.notes);
            return u;
        }

        Val binary(String op, Val l, Val r, PyParser.N src) {
            switch (op) {
                case "+":
                    if (l.k == Val.K.NUM && r.k == Val.K.NUM) {
                        return Val.num(l.n + r.n);
                    }
                    if (l.k == Val.K.ARR && r.k == Val.K.ARR) {
                        Val a = Val.arr();
                        a.a.addAll(l.a);
                        a.a.addAll(r.a);
                        return a;
                    }
                    return concat(l, r);
                case "-": case "*": case "/": case "//": case "%": case "**":
                    if (op.equals("%") && l.k == Val.K.STR) {
                        return percentFormat(l.s, r, src);
                    }
                    if (op.equals("*") && l.k == Val.K.STR && r.k == Val.K.NUM) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < (int) r.n && i < 1000; i++) {
                            sb.append(l.s);
                        }
                        return Val.str(sb.toString());
                    }
                    if (l.k == Val.K.NUM && r.k == Val.K.NUM) {
                        double x = l.n;
                        double y = r.n;
                        double res = op.equals("-") ? x - y : op.equals("*") ? x * y : op.equals("/") ? x / y
                                : op.equals("//") ? Math.floor(x / y) : op.equals("%") ? x - y * Math.floor(x / y) : Math.pow(x, y);
                        return Val.num(res);
                    }
                    return unknown(src.text);
                case "==": case "!=": case "is": case "is not": {
                    if (l.isDyn() || r.isDyn() || l.k == Val.K.OBJ || r.k == Val.K.OBJ || l.k == Val.K.ARR || r.k == Val.K.ARR) {
                        return unknown(src.text);
                    }
                    boolean eq = l.k == r.k ? str(l).equals(str(r)) : (l.k == Val.K.NUM && r.k == Val.K.NUM && l.n == r.n);
                    return Val.bool(op.equals("==") || op.equals("is") ? eq : !eq);
                }
                case "<": case ">": case "<=": case ">=":
                    if (l.k == Val.K.NUM && r.k == Val.K.NUM) {
                        return Val.bool(op.equals("<") ? l.n < r.n : op.equals(">") ? l.n > r.n : op.equals("<=") ? l.n <= r.n : l.n >= r.n);
                    }
                    return unknown(src.text);
                case "in": case "not in": {
                    boolean in;
                    if (l.k == Val.K.STR && r.k == Val.K.STR) {
                        in = r.s.contains(l.s);
                    } else if (l.k == Val.K.STR && r.k == Val.K.OBJ && !r.incomplete) {
                        in = r.o.containsKey(l.s);
                    } else {
                        return unknown(src.text);
                    }
                    return Val.bool(op.equals("in") == in);
                }
                case "|":
                    if (l.k == Val.K.OBJ && r.k == Val.K.OBJ) {
                        Val d = Val.obj();
                        d.o.putAll(l.o);
                        d.o.putAll(r.o);
                        d.incomplete = l.incomplete || r.incomplete;
                        return d;
                    }
                    return unknown(src.text);
                default:
                    return unknown(src.text);
            }
        }

        Val percentFormat(String fmt, Val args, PyParser.N src) {
            List<Val> list = new ArrayList<>();
            if (args.k == Val.K.ARR) {
                list.addAll(args.a);
            } else {
                list.add(args);
            }
            Val acc = Val.str("");
            int idx = 0;
            StringBuilder lit = new StringBuilder();
            for (int i = 0; i < fmt.length(); i++) {
                char c = fmt.charAt(i);
                if (c != '%' || i + 1 >= fmt.length()) {
                    lit.append(c);
                    continue;
                }
                char d = fmt.charAt(++i);
                if (d == '%') {
                    lit.append('%');
                    continue;
                }
                if ("sdirf".indexOf(d) < 0 || idx >= list.size()) {
                    return unknown(src.text);
                }
                acc = concat(acc, Val.str(lit.toString()));
                lit.setLength(0);
                acc = concat(acc, list.get(idx++));
            }
            return concat(acc, Val.str(lit.toString()));
        }

        // ------------------------------------------------------------ names

        /** "self.client.get" -> "client.get"; a variable bound to the client is treated the same way. */
        String normalized(PyParser.N n, Env env) {
            String d = dotted(n);
            if (d == null) {
                return null;
            }
            String first = d.contains(".") ? d.substring(0, d.indexOf('.')) : d;
            String rest = d.contains(".") ? d.substring(d.indexOf('.')) : "";
            Val v = env.get(first);
            if (v != null && v.k == Val.K.OBJ && v.ref instanceof ClassInfo && rest.startsWith(".client")) {
                return "client" + rest.substring(".client".length());
            }
            if (v != null && v.k == Val.K.OBJ && "client".equals(v.origin)) {
                return "client" + rest;
            }
            String mod = modules.get(first);
            if (mod != null && v == null) {
                return mod + rest;
            }
            return d;
        }

        String dotted(PyParser.N n) {
            if (n instanceof PyParser.Name) {
                return ((PyParser.Name) n).id;
            }
            if (n instanceof PyParser.Attr) {
                String o = dotted(((PyParser.Attr) n).obj);
                return o == null ? null : o + "." + ((PyParser.Attr) n).name;
            }
            return null;
        }

        // ------------------------------------------------------------ calls

        Val call(PyParser.Call c, Env env) {
            String d = normalized(c.fn, env);
            List<Val> args = new ArrayList<>();
            for (PyParser.N a : c.args) {
                if (a instanceof PyParser.Star) {
                    Val sp = eval(((PyParser.Star) a).e, env);
                    if (sp.k == Val.K.ARR) {
                        args.addAll(sp.a);
                    } else {
                        args.add(sp);
                    }
                } else {
                    args.add(eval(a, env));
                }
            }
            Map<String, Val> kw = new LinkedHashMap<>();
            for (Map.Entry<String, PyParser.N> e : c.kwargs.entrySet()) {
                kw.put(e.getKey(), eval(e.getValue(), env));
            }
            for (PyParser.N sk : c.starKw) {
                Val sp = eval(sk, env);
                if (sp.k == Val.K.OBJ) {
                    kw.putAll(sp.o);
                } else {
                    kw.put("**", sp);
                }
            }
            if (d != null && d.startsWith("client.")) {
                String m = d.substring("client.".length());
                if (CLIENT_METHODS.contains(m)) {
                    return clientCall(m, args, kw, c);
                }
                if (m.equals("headers.update")) {
                    if (!args.isEmpty() && args.get(0).k == Val.K.OBJ) {
                        for (Map.Entry<String, Val> e : args.get(0).o.entrySet()) {
                            client.headers.put(e.getKey(), e.getValue());
                        }
                    }
                    for (Map.Entry<String, Val> e : kw.entrySet()) {
                        client.headers.put(e.getKey(), e.getValue());
                    }
                    return Val.nul();
                }
                if (m.startsWith("cookies") || m.equals("close")) {
                    return Val.nul();
                }
            }
            if (d != null) {
                Val r = builtinOrModule(d, args, kw, c, env);
                if (r != null) {
                    return r;
                }
            }
            if (c.fn instanceof PyParser.Name) {
                Val f = env.get(((PyParser.Name) c.fn).id);
                if (f != null && f.k == Val.K.FN) {
                    return callFn(f, args, kw, null);
                }
            }
            if (c.fn instanceof PyParser.Attr) {
                PyParser.Attr at = (PyParser.Attr) c.fn;
                Val o = eval(at.obj, env);
                if (o.k == Val.K.OBJ && o.ref instanceof ClassInfo) {
                    PyParser.FuncDef f = findMethod((ClassInfo) o.ref, at.name, 0);
                    if (f != null) {
                        return callFn(fnVal(f, global), args, kw, o);
                    }
                }
                Val r = method(o, at.name, args, kw, c);
                if (r != null) {
                    return r;
                }
            }
            return unknown(c.text);
        }

        Val callFn(Val f, List<Val> args, Map<String, Val> kw, Val self) {
            if (depth >= MAX_DEPTH) {
                model.warn("Function nesting is too deep to follow (limit " + MAX_DEPTH + ").");
                return unknown("recursion");
            }
            depth++;
            try {
                PyParser.FuncDef def = (PyParser.FuncDef) f.ref;
                Env e = new Env(f.closure == null ? global : f.closure);
                int ai = 0;
                for (int i = 0; i < def.params.size(); i++) {
                    String p = def.params.get(i);
                    Val v;
                    if (i == 0 && self != null) {
                        v = self;
                    } else if (kw.containsKey(p)) {
                        v = kw.get(p);
                    } else if (ai < args.size()) {
                        v = args.get(ai++);
                    } else if (i < def.defaults.size() && def.defaults.get(i) != null) {
                        v = eval(def.defaults.get(i), e);
                    } else {
                        v = Val.undef();
                    }
                    e.set(p, v);
                }
                Frame fr = new Frame();
                execBlock(def.body, e, fr);
                return fr.value == null ? Val.nul() : fr.value;
            } finally {
                depth--;
            }
        }

        Val builtinOrModule(String d, List<Val> a, Map<String, Val> kw, PyParser.Call c, Env env) {
            Val a0 = a.isEmpty() ? Val.undef() : a.get(0);
            switch (d) {
                case "str": case "repr":
                    return a0.isDyn() ? a0 : Val.str(str(a0));
                case "int": case "float":
                    if (a0.k == Val.K.NUM) {
                        return d.equals("int") ? Val.num(String.valueOf((long) a0.n), Math.floor(a0.n)) : a0;
                    }
                    if (a0.k == Val.K.STR) {
                        try {
                            double v = Double.parseDouble(a0.s.trim());
                            return d.equals("int") ? Val.num(String.valueOf((long) v), Math.floor(v)) : Val.num(v);
                        } catch (NumberFormatException e) {
                            return unknown(c.text);
                        }
                    }
                    return a0.isDyn() ? a0 : unknown(c.text);
                case "bool":
                    return a0.isDyn() ? unknown(c.text) : Val.bool(Boolean.TRUE.equals(truthy(a0)));
                case "len":
                    if (a0.k == Val.K.ARR) {
                        return Val.num(a0.a.size());
                    }
                    if (a0.k == Val.K.STR) {
                        return Val.num(a0.s.length());
                    }
                    if (a0.k == Val.K.OBJ && !a0.incomplete) {
                        return Val.num(a0.o.size());
                    }
                    return unknown(c.text);
                case "dict": {
                    Val o = Val.obj();
                    if (a0.k == Val.K.OBJ) {
                        o.o.putAll(a0.o);
                        o.incomplete = a0.incomplete;
                    } else if (a0.k == Val.K.ARR) {
                        for (Val pair : a0.a) {
                            if (pair.k == Val.K.ARR && pair.a.size() == 2 && pair.a.get(0).k == Val.K.STR) {
                                o.o.put(pair.a.get(0).s, pair.a.get(1));
                            } else {
                                o.incomplete = true;
                            }
                        }
                    }
                    o.o.putAll(kw);
                    return o;
                }
                case "list": case "tuple": case "sorted": case "set":
                    return a0.k == Val.K.ARR ? a0 : unknown(c.text);
                case "range": {
                    if (a0.k == Val.K.NUM && a.size() == 1 || (a.size() == 2 && a0.k == Val.K.NUM && a.get(1).k == Val.K.NUM)) {
                        double lo = a.size() == 2 ? a0.n : 0;
                        double hi = a.size() == 2 ? a.get(1).n : a0.n;
                        if (hi - lo <= MAX_UNROLL) {
                            Val r = Val.arr();
                            for (double i = lo; i < hi; i++) {
                                r.a.add(Val.num(i));
                            }
                            return r;
                        }
                    }
                    return unknown(c.text);
                }
                case "print": case "isinstance":
                    return Val.nul();
                case "json.dumps": {
                    if (a0.isDyn()) {
                        return a0;
                    }
                    int indent = kw.containsKey("indent") && kw.get("indent").k == Val.K.NUM ? (int) kw.get("indent").n : 0;
                    return dumps(a0, indent);
                }
                case "json.loads":
                    if (a0.k == Val.K.STR) {
                        try {
                            return fromJson(JsonParser.parseString(a0.s));
                        } catch (RuntimeException e) {
                            return unknown(c.text);
                        }
                    }
                    return unknown(c.text);
                case "random.randint": case "random.randrange":
                    if (a.size() >= 2 && a0.k == Val.K.NUM && a.get(1).k == Val.K.NUM) {
                        double hi = d.endsWith("randrange") ? a.get(1).n - 1 : a.get(1).n;
                        return Val.dyn("${__Random(" + a0.s + "," + Val.fmt(hi) + ")}", false);
                    }
                    return unknown(c.text);
                case "random.random": case "random.uniform":
                    return Val.dyn("${__Random(0,1000000)}", false);
                case "random.choice": {
                    if (a0.k == Val.K.ARR && !a0.a.isEmpty()) {
                        StringBuilder sb = new StringBuilder("${__chooseRandom(");
                        boolean ok = true;
                        for (Val v : a0.a) {
                            if ((v.k != Val.K.STR && v.k != Val.K.NUM) || v.s.contains(",") || v.s.contains(")") || v.s.contains("$")) {
                                ok = false;
                                break;
                            }
                            sb.append(v.s).append(',');
                        }
                        if (ok) {
                            return Val.dyn(sb.append("rnd").append(++randomCounter).append(")}").toString(), true);
                        }
                    }
                    return unknown(c.text);
                }
                case "uuid.uuid4": case "uuid.uuid1":
                    return Val.dyn("${__UUID()}", true);
                case "time.time":
                    return Val.dyn("${__time(/1000,)}", false);
                case "time.sleep": case "gevent.sleep": {
                    if (a0.k == Val.K.NUM) {
                        pendingThink += Math.round(a0.n * 1000);
                    } else {
                        pendingWarn.add("sleep(" + shorten(c.args.isEmpty() ? "" : c.args.get(0).text) + ") on line " + c.line
                                + " has a run-time value and was not converted to a timer.");
                    }
                    return Val.nul();
                }
                case "base64.b64encode":
                    if (a0.k == Val.K.STR) {
                        return Val.str(Base64.getEncoder().encodeToString(a0.s.getBytes(StandardCharsets.UTF_8)));
                    }
                    return unknown(c.text);
                case "urllib.parse.quote": case "urllib.parse.quote_plus": case "quote": case "quote_plus":
                    if (!a0.isDyn()) {
                        String enc = K6Converter.encodeUriComponent(str(a0));
                        return Val.str(d.endsWith("plus") ? enc.replace("%20", "+") : enc);
                    }
                    return derived("${__urlencode(" + a0.s + ")}", a0, true);
                case "urllib.parse.urlencode": case "urlencode":
                    if (a0.k == Val.K.OBJ && !a0.incomplete) {
                        Val acc = Val.str("");
                        boolean first = true;
                        for (Map.Entry<String, Val> e : a0.o.entrySet()) {
                            acc = concat(acc, Val.str((first ? "" : "&") + K6Converter.encodeUriComponent(e.getKey()) + "="));
                            first = false;
                            acc = concat(acc, e.getValue().isDyn() ? e.getValue() : Val.str(K6Converter.encodeUriComponent(str(e.getValue()))));
                        }
                        return acc;
                    }
                    return unknown(c.text);
                case "os.getenv": case "os.environ.get": case "environ.get": case "getenv": {
                    if (a0.k == Val.K.STR) {
                        envSeen.add(a0.s);
                        Val dflt = a.size() > 1 ? a.get(1) : null;
                        if (dflt != null && (dflt.k == Val.K.STR || dflt.k == Val.K.NUM)) {
                            model.variables.putIfAbsent(a0.s, dflt.s);
                        }
                        Val v = Val.dyn("${" + a0.s + "}", true);
                        return v;
                    }
                    return unknown(c.text);
                }
                case "HTTPBasicAuth": case "requests.auth.HTTPBasicAuth": {
                    Val t = Val.arr();
                    t.a.addAll(a);
                    return t;
                }
                default:
                    return null;
            }
        }

        Val dumps(Val v, int indent) {
            Val out = Val.dyn("", true);
            boolean[] dynamic = new boolean[1];
            String json = JsonOut.toJson(v, indent, 0, out.notes, dynamic, true);
            if (json == null) {
                return Val.undef();
            }
            if (!dynamic[0]) {
                return Val.str(json);
            }
            out.s = json;
            return out;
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

        /** Methods on strings, lists and dicts. Returns null when the call is not one of them. */
        Val method(Val o, String name, List<Val> a, Map<String, Val> kw, PyParser.Call c) {
            Val a0 = a.isEmpty() ? Val.undef() : a.get(0);
            if (o.k == Val.K.STR) {
                switch (name) {
                    case "lower":
                        return Val.str(o.s.toLowerCase(Locale.ROOT));
                    case "upper":
                        return Val.str(o.s.toUpperCase(Locale.ROOT));
                    case "strip":
                        return Val.str(o.s.trim());
                    case "encode": case "decode":
                        return o;
                    case "rstrip":
                        return Val.str(o.s.replaceAll("\\s+$", ""));
                    case "format":
                        return format(o.s, a, kw, c);
                    case "replace":
                        if (a.size() >= 2 && a0.k == Val.K.STR && a.get(1).k == Val.K.STR) {
                            return Val.str(o.s.replace(a0.s, a.get(1).s));
                        }
                        return unknown(c.text);
                    case "join":
                        if (a0.k == Val.K.ARR) {
                            Val acc = Val.str("");
                            for (int i = 0; i < a0.a.size(); i++) {
                                acc = concat(acc, Val.str(i == 0 ? "" : o.s));
                                acc = concat(acc, a0.a.get(i));
                            }
                            return acc;
                        }
                        return unknown(c.text);
                    default:
                        return null;
                }
            }
            if (o.k == Val.K.RESP && name.equals("json")) {
                Val u = unknown(c.text);
                u.resp = o.resp;
                u.jsonPath = "$";
                return u;
            }
            if (o.k == Val.K.DYN && o.resp != null && o.jsonPath != null && name.equals("get") && a0.k == Val.K.STR) {
                Val u = unknown(c.text);
                u.resp = o.resp;
                u.jsonPath = a0.s.matches("[A-Za-z_][A-Za-z0-9_]*")
                        ? o.jsonPath + "." + a0.s
                        : o.jsonPath + "['" + a0.s.replace("'", "\\'") + "']";
                u.notes.addAll(0, o.notes);
                return u;
            }
            if (o.k == Val.K.OBJ) {
                switch (name) {
                    case "get": {
                        if (a0.k == Val.K.STR && o.o.containsKey(a0.s)) {
                            return o.o.get(a0.s);
                        }
                        if (a0.k == Val.K.STR && !o.incomplete) {
                            return a.size() > 1 ? a.get(1) : Val.nul();
                        }
                        return null;
                    }
                    case "update":
                        if (a0.k == Val.K.OBJ) {
                            o.o.putAll(a0.o);
                            o.incomplete |= a0.incomplete;
                        }
                        o.o.putAll(kw);
                        return Val.nul();
                    case "copy": {
                        Val r = Val.obj();
                        r.o.putAll(o.o);
                        r.incomplete = o.incomplete;
                        return r;
                    }
                    case "keys": {
                        Val r = Val.arr();
                        for (String k : o.o.keySet()) {
                            r.a.add(Val.str(k));
                        }
                        return r;
                    }
                    case "values": {
                        Val r = Val.arr();
                        r.a.addAll(o.o.values());
                        return r;
                    }
                    case "items": {
                        Val r = Val.arr();
                        for (Map.Entry<String, Val> e : o.o.entrySet()) {
                            Val pair = Val.arr();
                            pair.a.add(Val.str(e.getKey()));
                            pair.a.add(e.getValue());
                            r.a.add(pair);
                        }
                        return r;
                    }
                    default:
                        return null;
                }
            }
            if (o.k == Val.K.ARR && name.equals("append")) {
                o.a.add(a0);
                return Val.nul();
            }
            return null;
        }

        Val format(String fmt, List<Val> a, Map<String, Val> kw, PyParser.Call c) {
            Val acc = Val.str("");
            StringBuilder lit = new StringBuilder();
            int auto = 0;
            for (int i = 0; i < fmt.length(); i++) {
                char ch = fmt.charAt(i);
                if (ch == '{' && i + 1 < fmt.length() && fmt.charAt(i + 1) == '{') {
                    lit.append('{');
                    i++;
                } else if (ch == '}' && i + 1 < fmt.length() && fmt.charAt(i + 1) == '}') {
                    lit.append('}');
                    i++;
                } else if (ch == '{') {
                    int close = fmt.indexOf('}', i);
                    if (close < 0) {
                        return unknown(c.text);
                    }
                    String field = fmt.substring(i + 1, close);
                    String spec = null;
                    int colon = field.indexOf(':');
                    if (colon >= 0) {
                        spec = field.substring(colon + 1);
                        field = field.substring(0, colon);
                    }
                    Val v;
                    if (field.isEmpty()) {
                        v = auto < a.size() ? a.get(auto++) : null;
                    } else if (field.matches("\\d+")) {
                        int idx = Integer.parseInt(field);
                        v = idx < a.size() ? a.get(idx) : null;
                    } else {
                        v = kw.get(field);
                    }
                    if (v == null) {
                        return unknown(c.text);
                    }
                    if (spec != null && !spec.isEmpty() && !v.isDyn()) {
                        String f = formatSpec(v, spec);
                        if (f == null) {
                            return unknown(c.text);
                        }
                        v = Val.str(f);
                    }
                    acc = concat(acc, Val.str(lit.toString()));
                    lit.setLength(0);
                    acc = concat(acc, v);
                    i = close;
                } else {
                    lit.append(ch);
                }
            }
            return concat(acc, Val.str(lit.toString()));
        }

        // ------------------------------------------------------------ requests

        Val clientCall(String m, List<Val> a, Map<String, Val> kw, PyParser.Call c) {
            Val method;
            Val url;
            if (m.equals("request")) {
                method = a.size() > 0 ? a.get(0) : kw.getOrDefault("method", Val.undef());
                url = a.size() > 1 ? a.get(1) : kw.getOrDefault("url", Val.undef());
            } else {
                method = Val.str(m.toUpperCase(Locale.ROOT));
                url = a.size() > 0 ? a.get(0) : kw.getOrDefault("url", Val.undef());
            }
            Req r = new Req();
            r.sourceLine = c.line;
            Set<String> notes = new LinkedHashSet<>();
            if (method.k == Val.K.STR) {
                r.method = method.s.toUpperCase(Locale.ROOT);
            } else {
                r.method = kw.containsKey("json") || kw.containsKey("data") ? "POST" : "GET";
                r.warn("The HTTP method `" + shorten(c.args.isEmpty() ? "" : c.args.get(0).text) + "` is not known statically; "
                        + r.method + " was assumed. Check this request.");
            }

            // ---- url (relative paths are joined with the Locust host)
            collect(url, notes);
            String u = url.k == Val.K.UNDEF ? "" : str(url);
            if (!u.matches("(?i)^[a-z][a-z0-9+.-]*://.*") && !u.startsWith("${")) {
                String base;
                if (client.baseUrl != null && !client.baseUrl.isDyn() && client.baseUrl.k == Val.K.STR) {
                    base = client.baseUrl.s;
                } else if (client.baseUrl != null) {
                    base = str(client.baseUrl);
                    collect(client.baseUrl, notes);
                } else {
                    base = "${host}";
                    model.variables.putIfAbsent("host", "");
                    if (!hostWarned) {
                        hostWarned = true;
                        model.warn("No `host` attribute was found; the JMeter variable ${host} was added to User Defined Variables"
                                + " (empty) - set it to the target, e.g. https://example.com.");
                    }
                }
                u = join(base, u);
            }
            if (u.isEmpty()) {
                r.warn("The request URL could not be determined.");
            }

            // ---- query string: from the URL, then params=
            int hash = u.indexOf('#');
            if (hash >= 0) {
                u = u.substring(0, hash);
            }
            int q = u.indexOf('?');
            if (q >= 0) {
                r.query.addAll(Req.parseQuery(u.substring(q + 1)));
                u = u.substring(0, q);
            }
            Val params = kw.get("params");
            if (params != null) {
                collect(params, notes);
                addQueryParams(r, params);
            }
            r.url = u;

            // ---- headers
            Map<String, String> headers = new LinkedHashMap<>();
            for (Map.Entry<String, Val> ch : client.headers.entrySet()) {
                collect(ch.getValue(), notes);
                headers.put(ch.getKey(), str(ch.getValue()));
            }
            Val h = kw.get("headers");
            if (h != null && h.k == Val.K.OBJ) {
                for (Map.Entry<String, Val> e : h.o.entrySet()) {
                    collect(e.getValue(), notes);
                    if (e.getValue().k != Val.K.NULL) {
                        putHeader(headers, e.getKey(), str(e.getValue()));
                    }
                }
                if (h.incomplete) {
                    r.warn("Some headers could not be resolved and are missing.");
                    collect(h, notes);
                }
            } else if (h != null && h.k != Val.K.NULL && h.k != Val.K.UNDEF) {
                r.warn("The headers `" + shorten(h.s) + "` could not be resolved and are missing.");
                collect(h, notes);
            }
            Val auth = kw.containsKey("auth") ? kw.get("auth") : client.auth;
            if (auth != null && auth.k == Val.K.ARR && auth.a.size() == 2 && !auth.a.get(0).isDyn() && !auth.a.get(1).isDyn()) {
                if (!hasHeader(headers, "Authorization")) {
                    headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            (str(auth.a.get(0)) + ":" + str(auth.a.get(1))).getBytes(StandardCharsets.UTF_8)));
                }
            } else if (auth != null && auth.k != Val.K.NULL && auth.k != Val.K.UNDEF) {
                r.warn("Authentication `" + shorten(auth.k == Val.K.DYN ? auth.s : "auth") + "` could not be converted to an"
                        + " Authorization header; add an Authorization Manager.");
            }
            Val cookies = kw.get("cookies");
            if (cookies != null && cookies.k == Val.K.OBJ && !cookies.o.isEmpty()) {
                StringBuilder ck = new StringBuilder();
                for (Map.Entry<String, Val> e : cookies.o.entrySet()) {
                    collect(e.getValue(), notes);
                    ck.append(ck.length() > 0 ? "; " : "").append(e.getKey()).append('=').append(str(e.getValue()));
                }
                String old = headerValue(headers, "Cookie");
                putHeader(headers, "Cookie", old == null ? ck.toString() : old + "; " + ck);
            }

            // ---- body
            if (kw.containsKey("json") && kw.get("json").k != Val.K.NULL) {
                Val j = kw.get("json");
                collect(j, notes);
                r.body = j.isDyn() ? j.s : str(dumps(j, 0));
                if (!hasHeader(headers, "Content-Type")) {
                    headers.put("Content-Type", "application/json");
                }
            } else if (kw.containsKey("data") && kw.get("data").k != Val.K.NULL) {
                Val data = kw.get("data");
                collect(data, notes);
                if (data.k == Val.K.OBJ) {
                    for (Map.Entry<String, Val> e : data.o.entrySet()) {
                        collect(e.getValue(), notes);
                        r.form.add(new String[] {e.getKey(), str(e.getValue())});
                    }
                    if (data.incomplete) {
                        r.warn("Some form fields could not be resolved and are missing.");
                    }
                } else if (data.k == Val.K.ARR) {
                    for (Val pair : data.a) {
                        if (pair.k == Val.K.ARR && pair.a.size() == 2) {
                            r.form.add(new String[] {str(pair.a.get(0)), str(pair.a.get(1))});
                        }
                    }
                } else {
                    r.body = str(data);
                }
            }
            Val files = kw.get("files");
            if (files != null && files.k != Val.K.NULL) {
                r.multipart = true;
                if (files.k == Val.K.OBJ) {
                    for (String k : files.o.keySet()) {
                        r.form.add(new String[] {k, k});
                    }
                }
                r.warn("File upload (files=): the file content is not part of the script; select the file in the sampler's"
                        + " Files Upload tab.");
            }
            if (kw.containsKey("allow_redirects") && kw.get("allow_redirects").k == Val.K.BOOL && !kw.get("allow_redirects").b) {
                r.warn("allow_redirects=False is not converted.");
            }
            for (Map.Entry<String, String> e : headers.entrySet()) {
                r.headers.add(new String[] {e.getKey(), e.getValue()});
            }

            // ---- name, timers, context
            Val nameV = kw.get("name");
            String path = r.parts()[3];
            if (nameV != null && !nameV.isDyn() && nameV.k == Val.K.STR && !nameV.s.isEmpty()) {
                r.name = nameV.s;
            } else {
                r.name = r.method + " " + (path.isEmpty() ? (r.url.isEmpty() ? "request" : r.url) : path);
            }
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
            cur().children.add(ImportModel.Node.request(r));
            Val resp = new Val(Val.K.RESP);
            resp.resp = r;
            return resp;
        }

        void collect(Val v, Set<String> out) {
            if (v == null) {
                return;
            }
            out.addAll(v.notes);
            if (v.k == Val.K.OBJ && v.o != null) {
                for (Val c : v.o.values()) {
                    collect(c, out);
                }
            } else if (v.k == Val.K.ARR && v.a != null) {
                for (Val c : v.a) {
                    collect(c, out);
                }
            }
        }

        String join(String base, String path) {
            if (path.isEmpty()) {
                return base;
            }
            if (path.startsWith("?")) {
                return base + path;
            }
            boolean b = base.endsWith("/");
            boolean p = path.startsWith("/");
            return b && p ? base + path.substring(1) : (!b && !p ? base + "/" + path : base + path);
        }

        void addQueryParams(Req r, Val params) {
            if (params.k == Val.K.OBJ) {
                for (Map.Entry<String, Val> e : params.o.entrySet()) {
                    Val v = e.getValue();
                    if (v.k == Val.K.NULL) {
                        continue;
                    }
                    if (v.k == Val.K.ARR) {
                        for (Val x : v.a) {
                            r.query.add(new String[] {enc(e.getKey()), enc(x)});
                        }
                    } else {
                        r.query.add(new String[] {enc(e.getKey()), enc(v)});
                    }
                }
                if (params.incomplete) {
                    r.warn("Some query parameters could not be resolved and are missing.");
                }
            } else if (params.k == Val.K.STR) {
                r.query.addAll(Req.parseQuery(params.s));
            } else {
                r.warn("The query parameters `" + shorten(params.s) + "` could not be resolved and are missing.");
            }
        }

        String enc(String s) {
            return encodeKeepingVars(s);
        }

        String enc(Val v) {
            return encodeKeepingVars(str(v));
        }

        /** URL-encodes the static text but leaves JMeter ${...} references alone (requests does the same at run time). */
        String encodeKeepingVars(String s) {
            return plusForSpace(s);
        }

        /** requests / urllib encode query values with quote_plus: spaces become '+'. */
        String plusForSpace(String s) {
            StringBuilder out = new StringBuilder();
            int i = 0;
            while (i < s.length()) {
                int v = s.indexOf("${", i);
                if (v < 0) {
                    out.append(K6Converter.encodeUriComponent(s.substring(i)).replace("%20", "+"));
                    break;
                }
                out.append(K6Converter.encodeUriComponent(s.substring(i, v)).replace("%20", "+"));
                int depth = 0;
                int j = v + 1;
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
                out.append(s, v, Math.min(s.length(), j + 1));
                i = j + 1;
            }
            return out.toString();
        }

        boolean hasHeader(Map<String, String> h, String name) {
            return headerValue(h, name) != null;
        }

        String headerValue(Map<String, String> h, String name) {
            for (Map.Entry<String, String> e : h.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue();
                }
            }
            return null;
        }

        void putHeader(Map<String, String> h, String name, String value) {
            String existing = null;
            for (String k : h.keySet()) {
                if (k.equalsIgnoreCase(name)) {
                    existing = k;
                }
            }
            if (existing != null) {
                h.remove(existing);
            }
            h.put(name, value);
        }

        // ------------------------------------------------------------ finishing

        void finish() {
            for (ImportModel.Node n : model.requests()) {
                Req r = n.req;
                StringBuilder sb = new StringBuilder("Imported from Locust file ").append(file);
                if (r.sourceLine > 0) {
                    sb.append(", line ").append(r.sourceLine);
                }
                if (!r.jsonExtractors.isEmpty()) {
                    sb.append("\nCorrelation converted to JSON Extractor(s):");
                    for (String[] x : r.jsonExtractors) {
                        sb.append(" ${").append(x[0]).append('}');
                    }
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
                    model.warn("Environment variable " + env + " has no default value in the script; the JMeter variable ${" + env
                            + "} was added to User Defined Variables with an empty value.");
                }
            }
            if (model.requests().isEmpty()) {
                model.warn("No HTTP requests were found in this file (looked for self.client.get / post / put / patch / delete /"
                        + " head / options / request).");
            }
        }
    }
}
