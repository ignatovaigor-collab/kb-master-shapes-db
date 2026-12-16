package com.knowledgecoach.kb.assigner.app;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: the command-line options of one command: "--name value" pairs and "--flag" switches, checked against a list.
 * Place: used by Main and the command classes; commands read values through get(), required() and flag().
 * Contract: an unknown option, a repeated option or a value that starts with "--" is an IllegalArgumentException.
 * Verification: MainTest.
 */
final class Options {

    private final Map<String, String> values = new LinkedHashMap<>();
    private final Set<String> flags = new HashSet<>();

    static Options parse(String[] args, Set<String> valueOptions, Set<String> flagOptions) {
        Options options = new Options();
        int i = 1;
        while (i < args.length) {
            String name = args[i];
            if (flagOptions.contains(name)) {
                if (!options.flags.add(name)) throw new IllegalArgumentException("Option " + name + " is given twice");
                i++;
            } else if (valueOptions.contains(name)) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw new IllegalArgumentException("Option " + name + " needs a value");
                }
                if (options.values.put(name, args[i + 1]) != null) {
                    throw new IllegalArgumentException("Option " + name + " is given twice");
                }
                i += 2;
            } else {
                throw new IllegalArgumentException("Unknown option " + name);
            }
        }
        return options;
    }

    String get(String name) {
        return values.get(name);
    }

    String required(String name) {
        String value = values.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    boolean flag(String name) {
        return flags.contains(name);
    }
}
