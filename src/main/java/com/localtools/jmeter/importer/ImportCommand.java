package com.localtools.jmeter.importer;

import java.awt.event.ActionEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.filechooser.FileNameExtensionFilter;

import org.apache.jmeter.gui.GuiPackage;
import org.apache.jmeter.gui.action.Command;
import org.apache.jmeter.gui.action.Load;
import org.apache.jmeter.save.SaveService;
import org.apache.jorphan.collections.HashTree;

/**
 * Handles the two Tools-menu actions. JMeter discovers this class automatically
 * (it implements Command) and routes the menu action commands to it.
 */
public class ImportCommand implements Command {

    public static final String IMPORT_POSTMAN = "import_postman_collection";
    public static final String IMPORT_HAR = "import_har_file";

    private static final Set<String> COMMANDS = new HashSet<>();

    static {
        Collections.addAll(COMMANDS, IMPORT_POSTMAN, IMPORT_HAR);
    }

    @Override
    public Set<String> getActionNames() {
        return COMMANDS;
    }

    @Override
    public void doAction(ActionEvent e) {
        boolean postman = IMPORT_POSTMAN.equals(e.getActionCommand());
        java.awt.Component parent = GuiPackage.getInstance().getMainFrame();

        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle(postman ? "Select Postman Collection (JSON)" : "Select HAR file");
        fc.setFileFilter(postman
                ? new FileNameExtensionFilter("Postman collection (*.json)", "json")
                : new FileNameExtensionFilter("HAR file (*.har, *.json)", "har", "json"));
        if (fc.showOpenDialog(parent) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File in = fc.getSelectedFile();
        File out = new File(in.getParentFile(), baseName(in.getName()) + ".jmx");

        try {
            HashTree tree = postman ? PostmanConverter.convert(in) : HarConverter.convert(in);
            try (OutputStream os = new FileOutputStream(out)) {
                SaveService.saveTree(tree, os);
            }

            Object[] options = {"Replace current plan", "Merge into current plan", "Only save .jmx"};
            int choice = JOptionPane.showOptionDialog(parent,
                    "Converted successfully:\n" + out.getAbsolutePath(),
                    "Import complete", JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE,
                    null, options, options[0]);
                       if (choice == 0) {
                openInJMeter(e, out, false);
            } else if (choice == 1) {
                openInJMeter(e, out, true);
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(parent,
                    "Import failed: " + ex.getMessage(), "Import error", JOptionPane.ERROR_MESSAGE);
        }
    }



    /** Load.loadProjectFile is package-private, so call it reflectively. */
    private static void openInJMeter(ActionEvent e, File f, boolean merge) throws Exception {
        for (java.lang.reflect.Method m : Load.class.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("loadProjectFile") && p.length >= 3
                    && p[0] == ActionEvent.class && p[1] == File.class && p[2] == boolean.class) {
                m.setAccessible(true);
                Object[] args = new Object[p.length];
                args[0] = e;
                args[1] = f;
                args[2] = merge;
                for (int i = 3; i < p.length; i++) {
                    args[i] = p[i] == boolean.class ? Boolean.TRUE : null;
                }
                m.invoke(null, args);
                return;
            }
        }
        throw new IllegalStateException("Could not open the plan in the GUI. The file was saved at " + f);
    }
    private static String baseName(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }
}
