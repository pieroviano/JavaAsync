package javaasync.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Where each line of a generated Java file comes from: for every generated line, the line of the source file.
 *
 * <p>Every generated line is mapped, including the scaffolding of the state machines: a line the compiler
 * synthesized belongs to the source statement it was made for (a copied statement keeps its own lines), and the
 * lines that frame a method belong to the method's declaration. Lines are 1-based.
 *
 * <p>The map is line-based, like the JSR-45 mapping that debuggers use. Positions inside a line are not mapped:
 * editing features work on the desugared view of the source, whose offsets map back exactly.
 */
public final class SourceMap {

    /** The name of the JSR-45 stratum. */
    public static final String STRATUM = "JavaAsync";

    private static final int VERSION = 1;

    private final String sourceName;
    private final String generatedName;
    private final int[] sourceLines;

    private SourceMap(String sourceName, String generatedName, int[] sourceLines) {
        this.sourceName = Objects.requireNonNull(sourceName);
        this.generatedName = Objects.requireNonNull(generatedName);
        this.sourceLines = sourceLines;
    }

    /**
     * @param sourceName    the file name of the source, e.g. {@code Example.jasync}
     * @param generatedName the file name of the generated file, e.g. {@code Example.java}
     * @param sourceLines   the source line of each generated line: element {@code i} is for generated line
     *                      {@code i + 1}
     */
    public static SourceMap of(String sourceName, String generatedName, int[] sourceLines) {
        return new SourceMap(sourceName, generatedName, sourceLines.clone());
    }

    /** The map of a file that is copied unchanged. */
    public static SourceMap identity(String sourceName, String generatedName, int lineCount) {
        int[] lines = new int[lineCount];
        for (int i = 0; i < lineCount; i++) {
            lines[i] = i + 1;
        }
        return new SourceMap(sourceName, generatedName, lines);
    }

    /** The file name of the source. */
    public String sourceName() {
        return sourceName;
    }

    /** The file name of the generated Java file. */
    public String generatedName() {
        return generatedName;
    }

    /** The number of mapped generated lines. */
    public int generatedLineCount() {
        return sourceLines.length;
    }

    /** The source line of a generated line, or 0 if the line is not mapped. */
    public int sourceLine(int generatedLine) {
        return generatedLine >= 1 && generatedLine <= sourceLines.length ? sourceLines[generatedLine - 1] : 0;
    }

    /** The generated lines that come from a source line, ascending. */
    public List<Integer> generatedLines(int sourceLine) {
        List<Integer> result = new ArrayList<>();
        for (int i = 0; i < sourceLines.length; i++) {
            if (sourceLines[i] == sourceLine) {
                result.add(i + 1);
            }
        }
        return result;
    }

    /**
     * The JSON sidecar, conventionally {@code Name.java.jasyncmap}:
     * {@code {"version":1,"source":"Name.jasync","generated":"Name.java","lines":[1,1,2,...]}}, where element
     * {@code i} of {@code lines} is the source line of generated line {@code i + 1}.
     */
    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"version\":").append(VERSION).append(",\"source\":");
        Json.quote(sb, sourceName).append(",\"generated\":");
        Json.quote(sb, generatedName).append(",\"lines\":[");
        for (int i = 0; i < sourceLines.length; i++) {
            sb.append(i == 0 ? "" : ",").append(sourceLines[i]);
        }
        return sb.append("]}\n").toString();
    }

    /**
     * The JSR-45 {@code SourceDebugExtension} (SMAP) with the default stratum {@value #STRATUM}.
     *
     * @param sourcePath the path of the source file as the debugger should resolve it, normally relative to the
     *                   project root, e.g. {@code src/main/jasync/demo/Hello.jasync}; uses {@code /}
     */
    public String toSmap(String sourcePath) {
        StringBuilder sb = new StringBuilder();
        sb.append("SMAP\n").append(generatedName).append('\n').append(STRATUM).append('\n');
        sb.append("*S ").append(STRATUM).append('\n');
        sb.append("*F\n+ 1 ").append(sourceName).append('\n').append(sourcePath.replace('\\', '/')).append('\n');
        sb.append("*L\n");
        for (int i = 0; i < sourceLines.length; ) {
            // A run of generated lines that come from consecutive source lines is one entry.
            int run = 1;
            while (i + run < sourceLines.length && sourceLines[i + run] == sourceLines[i] + run) {
                run++;
            }
            // "#1" names the file explicitly: without it the JDK's JDI parser looks for file id 0 and fails.
            sb.append(sourceLines[i]).append("#1");
            if (run > 1) {
                sb.append(',').append(run);
            }
            sb.append(':').append(i + 1).append('\n');
            i += run;
        }
        return sb.append("*E\n").toString();
    }


    @Override
    public boolean equals(Object o) {
        return o instanceof SourceMap m && sourceName.equals(m.sourceName) && generatedName.equals(m.generatedName)
                && Arrays.equals(sourceLines, m.sourceLines);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sourceName, generatedName, Arrays.hashCode(sourceLines));
    }

    @Override
    public String toString() {
        return "SourceMap[" + sourceName + " -> " + generatedName + ", " + sourceLines.length + " lines]";
    }
}
