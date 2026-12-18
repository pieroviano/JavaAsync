package javaasync.compiler.semantic;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
 * wildcard when it is a type argument.
 */
final class TypePrinter {

    private TypePrinter() {
    }

    static Optional<String> print(TypeMirror type) {
        switch (type.getKind()) {
            case BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE:
                return Optional.of(type.toString());
            case ARRAY:
                return print(((ArrayType) type).getComponentType()).map(c -> c + "[]");
            case TYPEVAR:
                TypeVariable variable = (TypeVariable) type;
                return isCapture(variable)
                        ? print(variable.getUpperBound())
                        : Optional.of(variable.asElement().getSimpleName().toString());
            case DECLARED:
                return printDeclared((DeclaredType) type);
            default:
                return Optional.empty();
        }
    }

    private static Optional<String> printDeclared(DeclaredType type) {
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
                Optional<String> printed = arg.getKind() == TypeKind.WILDCARD ? printWildcard((WildcardType) arg)
                        : isCapture(arg) ? printCapture((TypeVariable) arg) : print(arg);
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
    private static Optional<String> printCapture(TypeVariable capture) {
        if (capture.getLowerBound().getKind() != TypeKind.NULL) {
            return print(capture.getLowerBound()).map(b -> "? super " + b);
        }
        TypeMirror upper = capture.getUpperBound();
        if (upper.getKind() == TypeKind.DECLARED
                && ((TypeElement) ((DeclaredType) upper).asElement()).getQualifiedName()
                        .contentEquals("java.lang.Object")) {
            return Optional.of("?");
        }
        return print(upper).map(b -> "? extends " + b);
    }

    private static Optional<String> printWildcard(WildcardType wildcard) {
        if (wildcard.getExtendsBound() != null) {
            return print(wildcard.getExtendsBound()).map(b -> "? extends " + b);
        }
        if (wildcard.getSuperBound() != null) {
            return print(wildcard.getSuperBound()).map(b -> "? super " + b);
        }
        return Optional.of("?");
    }
}
