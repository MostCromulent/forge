/*
 * Forge: Play Magic: the Gathering.
 * Copyright (C) 2011  Forge Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package forge.gui.card;

import forge.card.CardRules;
import forge.localinstance.properties.ForgeConstants;
import forge.util.FileUtil;
import forge.util.TextUtil;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class CardScriptInfo {
    private String text;
    private File file;

    public CardScriptInfo(final String text0, final File file0) {
        text = text0;
        file = file0;
    }

    public String getText() {
        return text;
    }

    public File getFile() {
        return file;
    }

    public boolean canEdit() {
        return file != null;
    }

    public boolean trySetText(final String text0) {
        if (file == null) { return false; }

        try (PrintWriter p = new PrintWriter(file)) {
            p.print(text0);
            if (!text0.endsWith(("\n"))){
                p.print("\n");
            }

            text = text0;
            return true;
        }
        catch (final Exception ex) {
            System.err.println("Problem writing file - " + file);
            ex.printStackTrace();
            return false;
        }
    }

    /** Moves the script to {@code target}, as a renamed card's file follows its name. False if it can't. */
    public boolean moveTo(final File target) {
        if (file == null || target.exists()) {
            return false;
        }
        try {
            Files.move(file.toPath(), target.toPath());
        } catch (final IOException ex) {
            return false;
        }
        file = target;
        return true;
    }

    /** A script not saved yet; {@link #saveAs} gives it a file. */
    public static CardScriptInfo newCard(final String text0) {
        return new CardScriptInfo(text0, null);
    }

    public boolean isNew() {
        return file == null;
    }

    /** Saves a new card's script in this folder, named after the card. False if that file exists or can't be written. */
    public boolean saveAs(final File dir, final String cardName, final String text0) {
        final String fileName = fileNameFor(TextUtil.normalizeText(cardName));
        final File target = new File(dir, fileName);
        if (fileName.equals(".txt") || target.exists()) {
            return false;
        }
        dir.mkdirs();
        file = target;
        if (!trySetText(text0)) {
            file = null;
            return false;
        }
        allScripts.put(fileName.substring(0, fileName.length() - 4), this);
        return true;
    }

    /** The script file name for a card name with its accents removed, as the card folders name them. */
    public static String fileNameFor(final String name) {
        return name.toLowerCase().replaceAll("[^-a-z0-9_\\s]","").replaceAll("[-\\s]","_").replaceAll("__","_") + ".txt";
    }

    private static Map<String, CardScriptInfo> allScripts = new ConcurrentHashMap<>();

    /**
     * The script a card was loaded from, which may be in any subfolder of the custom cards folder; else the one
     * found by its name in the usual folders. Read from the file each time: a script moved away and back must not
     * come back as the text it had when it left.
     */
    public static CardScriptInfo getScriptFor(final CardRules rules) {
        final String path = rules.getPath();
        if (path != null && new File(path).isFile()) {
            return new CardScriptInfo(FileUtil.readFileToString(new File(path)), new File(path));
        }
        return getScriptFor(rules.getNormalizedName());
    }
    public static CardScriptInfo getScriptFor(final String name) {
        CardScriptInfo script = allScripts.get(name);
        if (script == null) { //attempt to load script if not previously loaded
            final String filename = fileNameFor(name);
            String[] folders = {
                ForgeConstants.CARD_DATA_DIR + File.separator + String.valueOf(filename.charAt(0)),
                ForgeConstants.CARD_DATA_DIR + File.separator + "upcoming",
                ForgeConstants.USER_CUSTOM_CARDS_DIR + File.separator + String.valueOf(filename.charAt(0)),
                ForgeConstants.USER_CUSTOM_CARDS_DIR,
            };

            for (String folder : folders) {
               final File file = new File(folder + File.separator + filename);
               if (file.exists()) {
                   script = new CardScriptInfo(FileUtil.readFileToString(file), file);
                   allScripts.put(name, script);
                   break;
               }
            }
        }
        return script;
    }
}
