# Grammar baseline

The grammar is a fork of the Java grammar in
[antlr/grammars-v4](https://github.com/antlr/grammars-v4), directory `java/java`,
pinned at commit `23b0f922b5f71f98be3cf61447ee89ee9dd465c0` (2026-12-13).
That grammar targets Java 17 and covers some later syntax (record patterns,
`when` guards). It is distributed under the BSD licence kept in each file header.

| Upstream file                | Here                                                  |
|------------------------------|-------------------------------------------------------|
| `JavaLexer.g4`               | `src/main/antlr4/javaasync/grammar/JavaAsyncLexer.g4`  |
| `JavaParser.g4`              | `src/main/antlr4/javaasync/grammar/JavaAsyncParser.g4` |
| `Java/JavaParserBase.java`   | `src/main/java/javaasync/grammar/JavaAsyncParserBase.java` |

## Delta

Every change in the `.g4` files is marked with a `JavaAsync:` comment.

- Grammars renamed to `JavaAsyncLexer` / `JavaAsyncParser`; parser superclass renamed to `JavaAsyncParserBase`.
- Lexer: tokens `ASYNC` (`async`) and `AWAIT` (`await`).
- `classOrInterfaceModifier`: `ASYNC`. Semantic analysis rejects it on anything but a method.
- `interfaceMethodModifier`: `ASYNC`, so that it may follow `default`.
- `identifier`: `ASYNC` always; `AWAIT` only outside an async method body (predicate `isAwaitIdentifier()`).
- `expression`: `AWAIT expression` (`#AwaitExpression`) at unary-operator precedence, only inside an async
  method body (predicate `isAwaitKeyword()`).
- `JavaAsyncParserBase.IsNotIdentifierAssign`: `ASYNC` and `AWAIT` added to the identifier tokens.
- Fix: `classType` no longer repeats its first part without a `.` separator; upstream parsed the type pattern
  `o instanceof String s` as a class type `String s`.

`async` and `await` are not added to `typeIdentifier`, so a type named `async` or `await` is not supported.

## Updating

1. Download the upstream files at the new commit.
2. Apply the delta above (search for `JavaAsync:`), then update the commit in this file.
3. Run `mvnw verify`: the grammar tests include a corpus test that parses plain Java.
