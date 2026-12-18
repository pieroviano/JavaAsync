package javaasync.compiler.transform;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects, for one file, the source lines of the code that {@link StateMachineGenerator} puts in place of async
 * method bodies, and turns the rewritten text into the final text plus a line-by-line source map.
 *
 * <p>The generator's edits go through a {@code TokenStreamRewriter}, so the generated text is not known until all
 * methods are done. Each replaced body is therefore wrapped in markers made of a string that does not occur in the
 * source; {@link #finish} removes them and reads the line numbers from them.
 */
public final class SourceMapRecorder {

    private record Region(List<Integer> sourceLines, int endLine) {
    }

    private final String mark;
    private final List<Region> regions = new ArrayList<>();

    /** The result of {@link #finish}: the text, and the source line of each of its lines. */
    public record Output(String text, int[] sourceLines) {
    }

    /** @param sourceText the source of the file, which the markers must not occur in */
    public SourceMapRecorder(String sourceText) {
        String m = "﷐";
        while (sourceText.contains(m)) {
            m += "﷐";
        }
        this.mark = m;
    }

    /** The replacement text of a method body, with its markers. */
    String wrap(StateMachineGenerator.Body body, int endLine) {
        int id = regions.size();
        regions.add(new Region(body.sourceLines(), endLine));
        return mark + "B" + id + ";" + body.text() + mark + "E" + id + ";";
    }

    /** The replacement of whitespace that contains line breaks and is removed from the output. */
    String removedLines(int lineBreaks) {
        return mark + "L" + lineBreaks + ";";
    }

    /**
     * @param rewritten the text as rewritten, with markers
     * @param header    text put before it, which maps to source line 1
     */
    public Output finish(String rewritten, String header) {
        List<Integer> lines = new ArrayList<>();
        StringBuilder out = new StringBuilder(rewritten.length() + header.length());
        for (int i = header.indexOf('\n'); i >= 0; i = header.indexOf('\n', i + 1)) {
            lines.add(1);
        }
        out.append(header);

        Region region = null;
        int regionLine = 0;
        int sourceLine = 1; // the line of the original text at the current position, outside method bodies
        int lineSource = 1;
        boolean lineOpen = false;
        for (int i = 0; i < rewritten.length(); ) {
            if (rewritten.startsWith(mark, i)) {
                int kind = i + mark.length();
                int semicolon = rewritten.indexOf(';', kind);
                int n = Integer.parseInt(rewritten.substring(kind + 1, semicolon));
                switch (rewritten.charAt(kind)) {
                    case 'B' -> {
                        region = regions.get(n);
                        regionLine = 0;
                    }
                    case 'E' -> {
                        sourceLine = regions.get(n).endLine();
                        region = null;
                    }
                    default -> sourceLine += n; // 'L': line breaks that were removed from the text
                }
                i = semicolon + 1;
                continue;
            }
            char c = rewritten.charAt(i++);
            out.append(c);
            lineOpen = true;
            if (c == '\n') {
                lines.add(lineSource);
                lineOpen = false;
                if (region != null) {
                    regionLine++;
                    List<Integer> bodyLines = region.sourceLines();
                    lineSource = bodyLines.get(Math.min(regionLine, bodyLines.size() - 1));
                } else {
                    sourceLine++;
                    lineSource = sourceLine;
                }
            }
        }
        if (lineOpen) {
            lines.add(lineSource);
        }
        return new Output(out.toString(), lines.stream().mapToInt(Integer::intValue).toArray());
    }
}
