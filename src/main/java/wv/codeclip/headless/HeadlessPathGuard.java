package wv.codeclip.headless;

import wv.codeclip.AppMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;

/**
 * Headless path guard: every path the AI supplies goes through here.
 * Nothing outside the project root, no hidden/protocol/backup/properties
 * files, no executable-type files, no links or junctions.
 */
final class HeadlessPathGuard {

    static final class Denied extends Exception {
        Denied(String message) {
            super(message);
        }
    }

    static final long MAX_FILE_BYTES = 2L * 1024 * 1024;

    private static final Set<String> DENIED_DIRS
            = Set.of("backup", "backups", "protocol", "protocols", "node_modules");
    private static final Set<String> DENIED_EXT = Set.of(
            ".prtcl", ".properties", ".exe", ".dll", ".bat", ".cmd", ".com", ".scr",
            ".msi", ".ps1", ".psm1", ".vbs", ".vbe", ".wsf", ".jse", ".lnk", ".jar",
            ".sh", ".reg", ".hta", ".cpl");
    private static final Set<String> RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");
    private static final String FORBIDDEN_CHARS = "<>:\"|?*";

    private final Path rootReal;

    HeadlessPathGuard(Path rootReal) {
        this.rootReal = rootReal;
    }

    Path root() {
        return rootReal;
    }

    static boolean isDeniedDirName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith(".") || DENIED_DIRS.contains(n) || n.endsWith("_checkpoint");
    }

    /** Validates an AI-supplied relative path and returns it with '/' separators. */
    String normalize(String raw) throws Denied {
        if (raw == null) {
            throw new Denied("empty path");
        }
        String p = raw.strip().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.isEmpty()) {
            throw new Denied("empty path");
        }
        if (p.startsWith("/")) {
            throw new Denied("absolute paths are not allowed: " + raw);
        }
        if (p.length() > 240) {
            throw new Denied("path too long: " + raw);
        }
        String[] segs = p.split("/", -1);
        if (segs.length > 12) {
            throw new Denied("path too deep: " + raw);
        }
        for (int i = 0; i < segs.length; i++) {
            checkSegment(segs[i], raw);
            if (i < segs.length - 1 && isDeniedDirName(segs[i])) {
                throw new Denied("folder is not accessible headlessly: " + segs[i]);
            }
        }
        checkFileName(segs[segs.length - 1], raw);
        return p;
    }

    private static void checkSegment(String s, String raw) throws Denied {
        if (s.isEmpty()) {
            throw new Denied("empty path segment in: " + raw);
        }
        if (s.equals(".") || s.equals("..")) {
            throw new Denied("'.' and '..' are not allowed: " + raw);
        }
        if (s.startsWith(".")) {
            throw new Denied("hidden files and folders are not accessible: " + raw);
        }
        if (s.endsWith(".") || s.endsWith(" ")) {
            throw new Denied("name may not end with '.' or space: " + raw);
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || FORBIDDEN_CHARS.indexOf(c) >= 0) {
                throw new Denied("illegal character in path: " + raw);
            }
        }
        int dot = s.indexOf('.');
        String base = (dot < 0 ? s : s.substring(0, dot)).toLowerCase(Locale.ROOT);
        if (RESERVED.contains(base)) {
            throw new Denied("reserved device name: " + raw);
        }
    }

    private static void checkFileName(String name, String raw) throws Denied {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("buildinfo")) {
            throw new Denied("CodeClip's own files are not accessible: " + raw);
        }
        for (String ext : DENIED_EXT) {
            if (lower.endsWith(ext)) {
                throw new Denied("file type is not accessible headlessly (" + ext + "): " + raw);
            }
        }
        if (!AppMode.HTML.accepts(name)) {
            throw new Denied("file type is not part of HTML mode: " + raw);
        }
    }

    /** Resolves an already-normalized relative path to a real location inside the root. */
    Path resolve(String rel) throws Denied {
        Path cur = rootReal;
        for (String seg : rel.split("/")) {
            cur = cur.resolve(seg);
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    BasicFileAttributes a = Files.readAttributes(
                            cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (a.isSymbolicLink() || a.isOther()) {
                        throw new Denied("links and junctions are not followed: " + rel);
                    }
                    if (!cur.toRealPath().startsWith(rootReal)) {
                        throw new Denied("path escapes the project: " + rel);
                    }
                } catch (IOException e) {
                    throw new Denied("cannot inspect path: " + rel);
                }
            }
        }
        if (!cur.normalize().startsWith(rootReal)) {
            throw new Denied("path escapes the project: " + rel);
        }
        return cur;
    }
}