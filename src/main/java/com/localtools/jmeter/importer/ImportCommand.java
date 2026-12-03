package com.localtools.jmeter.importer;

import java.awt.event.ActionEvent;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.apache.jmeter.gui.action.Command;

/** Handles the Tools-menu action; JMeter discovers this class automatically. */
public class ImportCommand implements Command {

    public static final String IMPORT_ANY = "import_postman_har_openapi";

    private static final Set<String> COMMANDS = new HashSet<>();

    static {
        Collections.addAll(COMMANDS, IMPORT_ANY);
    }

    @Override
    public Set<String> getActionNames() {
        return COMMANDS;
    }

    @Override
    public void doAction(ActionEvent e) {
        ImportDialog.open(ImportDialog.mainFrame(), Importer.Type.AUTO, e);
    }
}
