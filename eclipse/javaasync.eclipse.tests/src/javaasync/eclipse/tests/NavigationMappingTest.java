package javaasync.eclipse.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import javaasync.eclipse.NavigationMapping;
import org.junit.Test;

/** The pure rules of the navigation: marker, words and columns, when to redirect. */
public class NavigationMappingTest {

    @Test
    public void markerIsFoundInTheFirstLinesOnly() {
        assertEquals("Greeter.jasync", NavigationMapping.generatedSourceName(
                List.of("// @javaasync-generated source=Greeter.jasync", "package demo;")));
        assertEquals("A.jasync", NavigationMapping.generatedSourceName(
                List.of("/* header */", "", "", "", "  //  @javaasync-generated   source=A.jasync")));
        assertNull("the sixth line is too late", NavigationMapping.generatedSourceName(
                List.of("", "", "", "", "", "// @javaasync-generated source=A.jasync")));
        assertNull(NavigationMapping.generatedSourceName(List.of("package demo;", "class A {}")));
        assertNull(NavigationMapping.generatedSourceName(List.of()));
    }

    @Test
    public void wordAtFindsTheIdentifierUnderOrTouchingTheColumn() {
        String line = "int x = x + foo(x);";
        assertEquals(new NavigationMapping.WordAt("x", 0, 4, 5), NavigationMapping.wordAt(line, 4));
        assertEquals("touching the end", "x", NavigationMapping.wordAt(line, 5).word());
        NavigationMapping.WordAt second = NavigationMapping.wordAt(line, 8);
        assertEquals("x", second.word());
        assertEquals("the second x of the line", 1, second.occurrence());
        assertEquals(2, NavigationMapping.wordAt(line, 17).occurrence());
        assertNull("only punctuation", NavigationMapping.wordAt("  ;;  ", 3));
        assertEquals("$frame is one identifier", "$frame", NavigationMapping.wordAt("a.$frame.x", 4).word());
    }

    @Test
    public void findWordPrefersTheSameOccurrenceThenTheFirst() {
        String line = "await foo(foo(1))";
        assertEquals(new NavigationMapping.Columns(6, 9), NavigationMapping.findWord(line, "foo", 0));
        assertEquals(new NavigationMapping.Columns(10, 13), NavigationMapping.findWord(line, "foo", 1));
        assertEquals("no third one: the first", new NavigationMapping.Columns(6, 9), NavigationMapping.findWord(line, "foo", 2));
        assertNull(NavigationMapping.findWord(line, "bar", 0));
        assertNull("a part of a longer identifier is no match", NavigationMapping.findWord("foobar", "foo", 0));
    }

    @Test
    public void redirectNeedsEverythingAndAMovedCursor() {
        assertTrue(NavigationMapping.shouldRedirect(true, true, 5, false));
        assertFalse("preference off", NavigationMapping.shouldRedirect(false, true, 5, false));
        assertFalse("not generated", NavigationMapping.shouldRedirect(true, false, 5, false));
        assertFalse("opened on purpose", NavigationMapping.shouldRedirect(true, true, 5, true));
        assertFalse("cursor on the marker line", NavigationMapping.shouldRedirect(true, true, 0, false));
    }
}
