package wv.codeclip.headless;

import wv.codeclip.model.PatchException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Swing-free @@FIND/@@REPLACE for headless mode.
 * Tier 1: exact, must match exactly once.
 * Tier 2: whitespace/indentation-tolerant match, only after the AI confirms it.
 * Anything looser is rejected.
 */
final class HeadlessFindReplace {

    /** Thrown when a decision from the AI is needed; the engine turns it into a CONFIRM response. */
    static final class NeedConfirmation extends RuntimeException {
        final String key;
        final String question;

        NeedConfirmation(String key, String question) {
            super(question, null, false, false);
            this.key = key;
            this.question = question;
        }
    }

    private static final Pattern WS = Pattern.compile("\\s+");

    private HeadlessFindReplace() {
    }

    static String apply(String fileName, String code, String find, String replace,
                        String key, Map<String, Boolean> decisions) throws PatchException {
        if (find == null || find.isBlank()) {
            throw new PatchException("@@FIND is empty.", fileName);
        }
        String f = find.replace("\r\n", "\n");
        String r = replace == null ? "" : replace.replace("\r\n", "\n");

        int first = code.indexOf(f);
        if (first >= 0) {
            if (code.indexOf(f, first + 1) >= 0) {
                throw new PatchException("@@FIND matches more than once in " + fileName
                        + " — add more surrounding lines so it is unique.", fileName);
            }
            return code.substring(0, first) + r + code.substring(first + f.length());
        }
        return tolerant(fileName, code, f, r, key, decisions);
    }

    private static String tolerant(String fileName, String code, String f, String r,
                                   String key, Map<String, Boolean> decisions) throws PatchException {
        String[] codeLines = code.split("\n", -1);
        List<String> findLines = new ArrayList<>(List.of(f.split("\n", -1)));
        while (!findLines.isEmpty() && findLines.get(0).isBlank()) {
            findLines.remove(0);
        }
        while (!findLines.isEmpty() && findLines.get(findLines.size() - 1).isBlank()) {
            findLines.remove(findLines.size() - 1);
        }
        if (findLines.isEmpty()) {
            throw new PatchException("@@FIND is empty.", fileName);
        }
        int n = findLines.size();
        String[] nf = new String[n];
        for (int i = 0; i < n; i++) {
            nf[i] = norm(findLines.get(i));
        }
        String[] nc = new String[codeLines.length];
        for (int i = 0; i < nc.length; i++) {
            nc[i] = norm(codeLines[i]);
        }

        List<Integer> hits = new ArrayList<>();
        for (int i = 0; i + n <= nc.length; i++) {
            boolean ok = true;
            for (int j = 0; j < n; j++) {
                if (!nc[i + j].equals(nf[j])) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                hits.add(i);
            }
        }

        if (hits.size() > 1) {
            throw new PatchException("@@FIND matches " + hits.size() + " places in " + fileName
                    + " when whitespace is ignored — add more surrounding lines so it is unique.", fileName);
        }
        if (hits.isEmpty()) {
            throw new PatchException(notFoundMessage(fileName, nc, nf[0]), fileName);
        }

        int start = hits.get(0);
        int end = start + n;
        List<String> all = Arrays.asList(codeLines);
        String actual = String.join("\n", all.subList(start, end));

        Boolean decision = decisions.get(key);
        if (decision == null) {
            throw new NeedConfirmation(key,
                    "No exact match for @@FIND in " + fileName + ", but one location matches when "
                    + "whitespace/indentation is ignored (line " + (start + 1) + ").\n"
                    + "--- requested @@FIND:\n" + f + "\n"
                    + "--- actual text in the file:\n" + actual + "\n"
                    + "--- Apply the replacement at this location?");
        }
        if (!decision) {
            throw new PatchException("@@FIND whitespace-tolerant match in " + fileName
                    + " was rejected.", fileName);
        }

        String rep = r.endsWith("\n") ? r.substring(0, r.length() - 1) : r;
        rep = reindent(rep, leadingWs(findLines.get(0)), leadingWs(codeLines[start]));

        List<String> out = new ArrayList<>(all.subList(0, start));
        if (!rep.isEmpty()) {
            out.addAll(Arrays.asList(rep.split("\n", -1)));
        }
        out.addAll(all.subList(end, all.size()));
        return String.join("\n", out);
    }

    private static String notFoundMessage(String fileName, String[] nc, String firstFindLine) {
        StringBuilder sb = new StringBuilder("@@FIND not found in " + fileName
                + " (exact or whitespace-tolerant).");
        List<Integer> firsts = new ArrayList<>();
        for (int i = 0; i < nc.length && firsts.size() < 3; i++) {
            if (!firstFindLine.isEmpty() && nc[i].equals(firstFindLine)) {
                firsts.add(i + 1);
            }
        }
        if (firsts.isEmpty()) {
            sb.append(" Not even the first FIND line was found — READ the file again, it may have changed.");
        } else {
            sb.append(" The first FIND line appears at line ").append(firsts)
              .append(", but the following lines differ. READ the file and copy the lines exactly.");
        }
        return sb.toString();
    }

    private static String norm(String s) {
        return WS.matcher(s.strip()).replaceAll(" ");
    }

    private static String leadingWs(String s) {
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return s.substring(0, i);
    }

    private static String reindent(String rep, String findLead, String actualLead) {
        if (findLead.equals(actualLead)) {
            return rep;
        }
        String[] lines = rep.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (!l.isBlank() && l.startsWith(findLead)) {
                lines[i] = actualLead + l.substring(findLead.length());
            }
        }
        return String.join("\n", lines);
    }
}