package javaasync.compiler.semantic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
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
 * and local classes (except those the async method declares), classes that are not accessible where the type is written, intersection and null types. A captured wildcard is written as its upper bound, or as a
 * wildcard when it is a type argument. A capture met again while its own bound is printed (an F-bound such as
 * {@code Enum<E extends Enum<E>>}) is written as an unbounded wildcard.
 */
final class TypePrinter {

    private TypePrinter() {
    }

    static Optional<String> print(TypeMirror type, Predicate<TypeElement> accessible,
                                  Predicate<TypeElement> nameableLocal, Function<TypeElement, String> localName) {
        return print(type, new Context(accessible, nameableLocal, localName,
                Collections.newSetFromMap(new IdentityHashMap<>())));
    }

    /** The accessibility test, and the captures being printed. */
    private record Context(Predicate<TypeElement> accessible, Predicate<TypeElement> nameableLocal,
                           Function<TypeElement, String> localName, Set<TypeMirror> printing) {
    }

    private static Optional<String> print(TypeMirror type, Context context) {
        switch (type.getKind()) {
            case BOOLEAN, BYTE, SHORT, INT, LONG, CHAR, FLOAT, DOUBLE:
                return Optional.of(type.toString());
            case ARRAY:
                return print(((ArrayType) type).getComponentType(), context).map(c -> c + "[]");
            case TYPEVAR:
                TypeVariable variable = (TypeVariable) type;
                if (!isCapture(variable)) {
                    return Optional.of(variable.asElement().getSimpleName().toString());
                }
                if (!context.printing().add(variable)) {
                    return Optional.empty();
                }
                try {
                    return print(variable.getUpperBound(), context);
                } finally {
                    context.printing().remove(variable);
                }
            case DECLARED:
                return printDeclared((DeclaredType) type, context);
            default:
                return Optional.empty();
        }
    }

    private static Optional<String> printDeclared(DeclaredType type, Context context) {
        TypeElement element = (TypeElement) type.asElement();
        boolean local = element.getNestingKind() == NestingKind.LOCAL;
        if (element.getNestingKind() == NestingKind.ANONYMOUS
                || (local ? !context.nameableLocal().test(element) : !context.accessible().test(element))) {
            return Optional.empty();
        }
        // An inner class of a parameterized type (Outer<T>.Inner) cannot be written by qualified name alone.
        if (!local && type.getEnclosingType().getKind() == TypeKind.DECLARED
                && !((DeclaredType) type.getEnclosingType()).getTypeArguments().isEmpty()) {
            return Optional.empty();
        }
        // A local class that the async method declares is written by its simple name.
        StringBuilder sb = new StringBuilder(local ? context.localName().apply(element) : element.getQualifiedName());
        if (!type.getTypeArguments().isEmpty()) {
            List<String> args = new ArrayList<>();
            for (TypeMirror arg : type.getTypeArguments()) {
                Optional<String> printed = arg.getKind() == TypeKind.WILDCARD
                        ? printWildcard((WildcardType) arg, context)
                        : isCapture(arg) ? printCapture((TypeVariable) arg, context) : print(arg, context);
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
    private static Optional<String> printCapture(TypeVariable capture, Context context) {
        if (!context.printing().add(capture)) {
            return Optional.of("?");
        }
        try {
            return printCaptureBounds(capture, context);
        } finally {
            context.printing().remove(capture);
        }
    }

    private static Optional<String> printCaptureBounds(TypeVariable capture, Context context) {
        if (capture.getLowerBound().getKind() != TypeKind.NULL) {
            return print(capture.getLowerBound(), context).map(b -> "? super " + b);
        }
        TypeMirror upper = capture.getUpperBound();
        if (upper.getKind() == TypeKind.DECLARED
                && ((TypeElement) ((DeclaredType) upper).asElement()).getQualifiedName()
                        .contentEquals("java.lang.Object")) {
            return Optional.of("?");
        }
        return print(upper, context).map(b -> "? extends " + b);
    }

    private static Optional<String> printWildcard(WildcardType wildcard, Context context) {
        if (wildcard.getExtendsBound() != null) {
            return print(wildcard.getExtendsBound(), context).map(b -> "? extends " + b);
        }
        if (wildcard.getSuperBound() != null) {
            return print(wildcard.getSuperBound(), context).map(b -> "? super " + b);
        }
        return Optional.of("?");
    }
}
