package javaasync.compiler.semantic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;

/**
 * Writes a type as Java source, with fully qualified names. Empty for types that cannot be written: anonymous
 * and local classes, intersection and null types. A captured wildcard is written as its upper bound, or as a
 * wildcard when it is a type argument. A capture met again while its own bound is printed (an F-bound such as
 * {@code Enum<E extends Enum<E>>}) is written as an unbounded wildcard.
 */
final class TypePrinter {

    private TypePrinter() {
    }

    static Optional<String> print(TypeMirror type) {
        return print(type, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static Optional<String> print(TypeMirror type, Set<TypeMirror> printing) {
        switch (type.getKind()) {
            case BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE:
                return Optional.of(type.toString());
            case ARRAY:
                return print(((ArrayType) type).getComponentType(), printing).map(c -> c + "[]");
            case TYPEVAR:
                TypeVariable variable = (TypeVariable) type;
                if (!isCapture(variable)) {
                    return Optional.of(variable.asElement().getSimpleName().toString());
                }
                if (!printing.add(variable)) {
                    return Optional.empty();
                }
                try {
                    return print(variable.getUpperBound(), printing);
                } finally {
                    printing.remove(variable);
                }
            case DECLARED:
                return printDeclared((DeclaredType) type, printing);
            default:
                return Optional.empty();
        }
    }

    private static Optional<String> printDeclared(DeclaredType type, Set<TypeMirror> printing) {
        TypeElement element = (TypeElement) type.asElement();
        if (element.getNestingKind() == NestingKind.LOCAL || element.getNestingKind() == NestingKind.ANONYMOUS) {
            return Optional.empty();
        }
        // An inner class of a parameterized type (Outer<T>.Inner) cannot be written by qualified name alone.
        if (type.getEnclosingType().getKind() == TypeKind.DECLARED
                && !((DeclaredType) type.getEnclosingType()).getTypeArguments().isEmpty()) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder(element.getQualifiedName());
        if (!type.getTypeArguments().isEmpty()) {
            List<String> args = new ArrayList<>();
            for (TypeMirror arg : type.getTypeArguments()) {
                Optional<String> printed = arg.getKind() == TypeKind.WILDCARD ? printWildcard((WildcardType) arg, printing)
                        : isCapture(arg) ? printCapture((TypeVariable) arg, printing) : print(arg, printing);
                if (printed.isEmpty()) {
                    return Optional.empty();
                }
                args.add(printed.get());
            }
            sb.append('<').append(String.join(", ", args)).append('>');
        }
        return Optional.of(sb.toString());
    }

    // javac's captured wildcards are type variables without a declaration in the source.
    private static boolean isCapture(TypeMirror type) {
        return type.getKind() == TypeKind.TYPEVAR && type.toString().startsWith("capture#");
    }

    /** A captured wildcard as a type argument: a wildcard again, so that the captured value is assignable. */
    private static Optional<String> printCapture(TypeVariable capture, Set<TypeMirror> printing) {
        if (!printing.add(capture)) {
            return Optional.of("?");
        }
        try {
            return printCaptureBounds(capture, printing);
        } finally {
            printing.remove(capture);
        }
    }

    private static Optional<String> printCaptureBounds(TypeVariable capture, Set<TypeMirror> printing) {
        if (capture.getLowerBound().getKind() != TypeKind.NULL) {
            return print(capture.getLowerBound(), printing).map(b -> "? super " + b);
        }
        TypeMirror upper = capture.getUpperBound();
        if (upper.getKind() == TypeKind.DECLARED
                && ((TypeElement) ((DeclaredType) upper).asElement()).getQualifiedName()
                        .contentEquals("java.lang.Object")) {
            return Optional.of("?");
        }
        return print(upper, printing).map(b -> "? extends " + b);
    }

    private static Optional<String> printWildcard(WildcardType wildcard, Set<TypeMirror> printing) {
        if (wildcard.getExtendsBound() != null) {
            return print(wildcard.getExtendsBound(), printing).map(b -> "? extends " + b);
        }
        if (wildcard.getSuperBound() != null) {
            return print(wildcard.getSuperBound(), printing).map(b -> "? super " + b);
        }
        return Optional.of("?");
    }
}
