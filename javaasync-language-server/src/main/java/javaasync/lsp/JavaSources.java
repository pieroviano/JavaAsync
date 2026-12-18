package javaasync.lsp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javaasync.compiler.ide.ElementInfo;
import javax.lang.model.element.ElementKind;

/**
 * Finds the declaration of a class, method or field in the {@code .java} sources of a project, for go to
 * definition. It reads the text with a light scanner (no parsing), which is enough to find a name at the right
 * nesting: comments, strings and calls do not confuse it.
 */
final class JavaSources {

    /** A found declaration: the file, its text, and the name's range in the text. */
    record Found(Path file, String text, int start, int end) {
    }

    private record Token(String text, int start, int end, int depth) {
        boolean is(String s) {
            return text.equals(s);
        }

        boolean isIdentifier() {
            return !text.isEmpty() && Character.isJavaIdentifierStart(text.charAt(0));
        }
    }

    private JavaSources() {
    }

    static Optional<Found> locate(List<Path> roots, ElementInfo element) {
        if (element.topLevelType().isEmpty() || element.ownerType().isEmpty()) {
            return Optional.empty();
        }
        String top = element.topLevelType().get();
        String owner = element.ownerType().get();
        String relative = top.replace('.', '/') + ".java";
        for (Path root : roots) {
            Path file = root.resolve(relative);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                Optional<Found> found = find(file, text, top, owner, element);
                if (found.isPresent()) {
                    return found;
                }
            } catch (IOException e) {
                // Not readable: try the next root.
            }
        }
        return Optional.empty();
    }

    private static Optional<Found> find(Path file, String text, String top, String owner, ElementInfo element) {
        List<Token> tokens = tokenize(text);
        // Walk down to the type that declares the element: the names after the top-level type.
        String topSimple = top.substring(top.lastIndexOf('.') + 1);
        int type = findType(tokens, 0, -1, topSimple);
        if (type < 0) {
            return Optional.empty();
        }
        String[] chain = owner.length() > top.length() ? owner.substring(top.length() + 1).split("\\.") : new String[0];
        for (String name : chain) {
            int container = bodyStart(tokens, type);
            int next = container < 0 ? -1 : findType(tokens, container, tokens.get(container).depth(), name);
            if (next < 0) {
                return Optional.empty();
            }
            type = next;
        }
        if (element.kind().isClass() || element.kind().isInterface()) {
            Token t = tokens.get(type);
            return Optional.of(new Found(file, text, t.start(), t.end()));
        }
        int open = bodyStart(tokens, type);
        if (open < 0) {
            return Optional.empty();
        }
        int member = findMember(tokens, open, element, tokens.get(type).text());
        Token t = tokens.get(member < 0 ? type : member);
        return Optional.of(new Found(file, text, t.start(), t.end()));
    }

    /** The index of the '{' that opens the body of the type whose name is at {@code nameIndex}. */
    private static int bodyStart(List<Token> tokens, int nameIndex) {
        for (int i = nameIndex + 1; i < tokens.size(); i++) {
            if (tokens.get(i).is("{")) {
                return i;
            }
        }
        return -1;
    }

    /** The index of the name token of the type {@code name} declared directly in the container, or -1. */
    private static int findType(List<Token> tokens, int from, int containerDepth, String name) {
        int memberDepth = containerDepth + 1;
        for (int i = from; i + 1 < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.depth() < memberDepth && i > from) {
                break; // left the container
            }
            if (t.depth() == memberDepth && (t.is("class") || t.is("interface") || t.is("enum") || t.is("record"))
                    && tokens.get(i + 1).is(name)) {
                return i + 1;
            }
        }
        return -1;
    }

    private static int findMember(List<Token> tokens, int open, ElementInfo element, String typeName) {
        int memberDepth = tokens.get(open).depth() + 1;
        ElementKind kind = element.kind();
        boolean method = kind == ElementKind.METHOD || kind == ElementKind.CONSTRUCTOR;
        int fallback = -1;
        for (int i = open + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.depth() < memberDepth) {
                break;
            }
            if (t.depth() != memberDepth || !t.isIdentifier() || !t.is(element.name())) {
                continue;
            }
            Token prev = tokens.get(i - 1);
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
            if (next == null) {
                continue;
            }
            if (method) {
                if (!next.is("(") || prev.is(".") || prev.is("new") || prev.is("@")) {
                    continue;
                }
                boolean typeBefore = prev.isIdentifier() || prev.is(">") || prev.is("]");
                boolean fits = kind == ElementKind.CONSTRUCTOR
                        ? prev.is("{") || prev.is("}") || prev.is(";") || prev.is(")")
                                || prev.isIdentifier() && isModifier(prev.text())
                        : typeBefore && !isModifier(prev.text());
                if (!fits) {
                    continue;
                }
                if (fallback < 0) {
                    fallback = i;
                }
                if (element.parameterCount() < 0 || parameterCount(tokens, i + 1) == element.parameterCount()) {
                    return i;
                }
            } else if (kind == ElementKind.ENUM_CONSTANT) {
                if (prev.is("{") || prev.is(",") || prev.is(";")) {
                    return i;
                }
            } else if (next.is("=") || next.is(";") || next.is(",")) {
                if (prev.isIdentifier() || prev.is(">") || prev.is("]")) {
                    return i;
                }
            }
        }
        return fallback;
    }

    private static boolean isModifier(String s) {
        return switch (s) {
            case "public", "protected", "private", "static", "final", "abstract", "synchronized", "native",
                 "default", "strictfp" -> true;
            default -> false;
        };
    }

    /** The number of parameters of the list that opens at the '(' token. */
    private static int parameterCount(List<Token> tokens, int open) {
        int depth = 0;
        int count = 0;
        boolean any = false;
        for (int i = open; i < tokens.size(); i++) {
            String t = tokens.get(i).text();
            if (t.equals("(") || t.equals("<") || t.equals("[")) {
                depth++;
            } else if (t.equals(")") || t.equals(">") || t.equals("]")) {
                depth--;
                if (depth == 0) {
                    return any ? count + 1 : 0;
                }
            } else if (t.equals(",") && depth == 1) {
                count++;
            } else if (depth == 1 || depth > 1) {
                any = true;
            }
        }
        return any ? count + 1 : 0;
    }

    /** Identifiers, numbers and single punctuation characters, with the brace depth; comments and strings are skipped. */
    private static List<Token> tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        int depth = 0;
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (text.startsWith("//", i)) {
                int eol = text.indexOf('\n', i);
                i = eol < 0 ? n : eol;
            } else if (text.startsWith("/*", i)) {
                int close = text.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
            } else if (text.startsWith("\"\"\"", i)) {
                int close = text.indexOf("\"\"\"", i + 3);
                i = close < 0 ? n : close + 3;
            } else if (c == '"' || c == '\'') {
                i++;
                while (i < n && text.charAt(i) != c && text.charAt(i) != '\n') {
                    i += text.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else if (Character.isJavaIdentifierPart(c)) {
                int j = i;
                while (j < n && Character.isJavaIdentifierPart(text.charAt(j))) {
                    j++;
                }
                tokens.add(new Token(text.substring(i, j), i, j, depth));
                i = j;
            } else {
                if (c == '{') {
                    tokens.add(new Token("{", i, i + 1, depth));
                    depth++;
                } else if (c == '}') {
                    depth = Math.max(0, depth - 1);
                    tokens.add(new Token("}", i, i + 1, depth));
                } else {
                    tokens.add(new Token(String.valueOf(c), i, i + 1, depth));
                }
                i++;
            }
        }
        return tokens;
    }
}
