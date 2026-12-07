package com.localtools.jmeter.importer;

import java.util.HashMap;
import java.util.Map;

/** Lexical scope used by the script converters. */
final class Env {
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
