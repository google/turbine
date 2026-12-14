/*
 * Copyright 2016 Google Inc. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.turbine.parse;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.common.truth.TruthJUnit.assume;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.reflect.ClassPath;
import com.google.common.truth.Expect;
import com.google.turbine.cache.StringCache;
import com.google.turbine.diag.SourceFile;
import com.google.turbine.diag.TurbineDiagnostic;
import com.google.turbine.diag.TurbineError;
import com.google.turbine.escape.SourceCodeEscapers;
import com.google.turbine.model.TurbineJavadoc;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class LexerTest {

  @Rule public final Expect expect = Expect.create();

  @Test
  public void testSimple() {
    assertThat(lex("\nasd dsa\n")).containsExactly("IDENT(asd)", "IDENT(dsa)", "EOF");
  }

  @Test
  public void testOperator() {
    assertThat(lex("\nasd++asd\n")).containsExactly("IDENT(asd)", "INCR", "IDENT(asd)", "EOF");
  }

  @Test
  public void boolLiteral() {
    lexerComparisonTest("0b0101__01010");
    assertThat(lex("1 + 0b1000100101"))
        .containsExactly("INT_LITERAL(1)", "PLUS", "INT_LITERAL(0b1000100101)", "EOF");
  }

  @Test
  public void octalLiteral() {
    assertThat(lex("1 + 01234567"))
        .containsExactly("INT_LITERAL(1)", "PLUS", "INT_LITERAL(01234567)", "EOF");
  }

  @Test
  public void testLiteral() {
    assertThat(lex("0L")).containsExactly("LONG_LITERAL(0L)", "EOF");
    assertThat(lex("0")).containsExactly("INT_LITERAL(0)", "EOF");
    assertThat(lex("0x7fff_ffff")).containsExactly("INT_LITERAL(0x7fff_ffff)", "EOF");
    assertThat(lex("0177_7777_7777")).containsExactly("INT_LITERAL(0177_7777_7777)", "EOF");
    assertThat(lex("0b0111_1111_1111_1111_1111_1111_1111_1111"))
        .containsExactly("INT_LITERAL(0b0111_1111_1111_1111_1111_1111_1111_1111)", "EOF");
    assertThat(lex("0x8000_0000")).containsExactly("INT_LITERAL(0x8000_0000)", "EOF");
    assertThat(lex("0200_0000_0000")).containsExactly("INT_LITERAL(0200_0000_0000)", "EOF");
    assertThat(lex("0b1000_0000_0000_0000_0000_0000_0000_0000"))
        .containsExactly("INT_LITERAL(0b1000_0000_0000_0000_0000_0000_0000_0000)", "EOF");
    assertThat(lex("0xffff_ffff")).containsExactly("INT_LITERAL(0xffff_ffff)", "EOF");
    assertThat(lex("0377_7777_7777")).containsExactly("INT_LITERAL(0377_7777_7777)", "EOF");
    assertThat(lex("0b1111_1111_1111_1111_1111_1111_1111_1111"))
        .containsExactly("INT_LITERAL(0b1111_1111_1111_1111_1111_1111_1111_1111)", "EOF");
  }

  @Test
  public void testLong() {
    assertThat(lex("1l")).containsExactly("LONG_LITERAL(1l)", "EOF");
    assertThat(lex("9223372036854775807L"))
        .containsExactly("LONG_LITERAL(9223372036854775807L)", "EOF");
    assertThat(lex("-9223372036854775808L"))
        .containsExactly("MINUS", "LONG_LITERAL(9223372036854775808L)", "EOF");
    assertThat(lex("0x7fff_ffff_ffff_ffffL"))
        .containsExactly("LONG_LITERAL(0x7fff_ffff_ffff_ffffL)", "EOF");
    assertThat(lex("07_7777_7777_7777_7777_7777L"))
        .containsExactly("LONG_LITERAL(07_7777_7777_7777_7777_7777L)", "EOF");
    assertThat(
            lex(
                "0b0111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111L"))
        .containsExactly(
            "LONG_LITERAL(0b0111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111L)",
            "EOF");
    assertThat(lex("0x8000_0000_0000_0000L"))
        .containsExactly("LONG_LITERAL(0x8000_0000_0000_0000L)", "EOF");
    assertThat(lex("010_0000_0000_0000_0000_0000L"))
        .containsExactly("LONG_LITERAL(010_0000_0000_0000_0000_0000L)", "EOF");
    assertThat(
            lex(
                "0b1000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000L"))
        .containsExactly(
            "LONG_LITERAL(0b1000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000_0000L)",
            "EOF");
    assertThat(lex("0xffff_ffff_ffff_ffffL"))
        .containsExactly("LONG_LITERAL(0xffff_ffff_ffff_ffffL)", "EOF");
    assertThat(lex("017_7777_7777_7777_7777_7777L"))
        .containsExactly("LONG_LITERAL(017_7777_7777_7777_7777_7777L)", "EOF");
    assertThat(
            lex(
                "0b1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111L"))
        .containsExactly(
            "LONG_LITERAL(0b1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111_1111L)",
            "EOF");
  }

  @Test
  public void testDoubleLiteral() {
    assertThat(lex("1D")).containsExactly("DOUBLE_LITERAL(1D)", "EOF");
    assertThat(lex("123d")).containsExactly("DOUBLE_LITERAL(123d)", "EOF");
    assertThat(lex("1.7976931348623157e308"))
        .containsExactly("DOUBLE_LITERAL(1.7976931348623157e308)", "EOF");
    assertThat(lex("4.9e-324")).containsExactly("DOUBLE_LITERAL(4.9e-324)", "EOF");
  }

  @Test
  public void testFloatLiteral() {
    assertThat(lex("1F")).containsExactly("FLOAT_LITERAL(1F)", "EOF");
    assertThat(lex("123f")).containsExactly("FLOAT_LITERAL(123f)", "EOF");
    assertThat(lex("3.4028235e38f")).containsExactly("FLOAT_LITERAL(3.4028235e38f)", "EOF");
    assertThat(lex("1.40e-45f")).containsExactly("FLOAT_LITERAL(1.40e-45f)", "EOF");
  }

  @Test
  public void testComment() {
    assertThat(lex("a//comment\nb //comment")).containsExactly("IDENT(a)", "IDENT(b)", "EOF");
    assertThat(lex("a/*comment*/\nb /*comment**/c/*asd*/"))
        .containsExactly("IDENT(a)", "IDENT(b)", "IDENT(c)", "EOF");
  }

  @Test
  public void testStringLiteral() {
    assertThat(lex("\"asd\" \"\\n\""))
        .containsExactly("STRING_LITERAL(asd)", "STRING_LITERAL(\\n)", "EOF");
  }

  @Test
  public void charLiteral() {
    assertThat(lex("'a' '\\t' '\\r'"))
        .containsExactly("CHAR_LITERAL(a)", "CHAR_LITERAL(\\t)", "CHAR_LITERAL(\\r)", "EOF");
  }

  @Test
  public void negativeInt() {
    assertThat(lex("(int)-1"))
        .containsExactly("LPAREN", "INT", "RPAREN", "MINUS", "INT_LITERAL(1)", "EOF");
  }

  @Test
  public void importStmt() {
    assertThat(lex("import com.google.Foo;"))
        .containsExactly(
            "IMPORT", "IDENT(com)", "DOT", "IDENT(google)", "DOT", "IDENT(Foo)", "SEMI", "EOF");
  }

  @Test
  public void annotation() {
    assertThat(lex("@GwtCompatible(serializable = true, emulated = true)"))
        .containsExactly(
            "AT",
            "IDENT(GwtCompatible)",
            "LPAREN",
            "IDENT(serializable)",
            "ASSIGN",
            "TRUE",
            "COMMA",
            "IDENT(emulated)",
            "ASSIGN",
            "TRUE",
            "RPAREN",
            "EOF");
  }

  @Test
  public void operators() {
    assertThat(
            lex(
                "=   >   <   !   ~   ?   :   ->\n"
                    + "==  >=  <=  !=  &&  ||  ++  --\n"
                    + "+   -   *   /   &   |   ^   %   <<   >>   >>>\n"
                    + "+=  -=  *=  /=  &=  |=  ^=  %=  <<=  >>=  >>>="))
        .containsExactly(
            "ASSIGN", "GT", "LT", "NOT", "TILDE", "COND", "COLON", "ARROW", "EQ", "GTE", "LTE",
            "NOTEQ", "ANDAND", "OROR", "INCR", "DECR", "PLUS", "MINUS", "MULT", "DIV", "AND", "OR",
            "XOR", "MOD", "LTLT", "GTGT", "GTGTGT", "PLUSEQ", "MINUSEQ", "MULTEQ", "DIVEQ", "ANDEQ",
            "OREQ", "XOREQ", "MODEQ", "LTLTE", "GTGTE", "GTGTGTE", "EOF");
  }

  @Test
  public void keywords() {
    assertThat(
            lex(
                "    abstract   continue   for          new         switch\n"
                    + "    assert     default    if           package     synchronized\n"
                    + "    boolean    do         goto         private     this\n"
                    + "    break      double     implements   protected   throw\n"
                    + "    byte       else       import       public      throws\n"
                    + "    case       enum       instanceof   return      transient\n"
                    + "    catch      extends    int          short       try\n"
                    + "    char       final      interface    static      void\n"
                    + "    class      finally    long         strictfp    volatile\n"
                    + "    const      float      native       super       while\n"
                    + "    true       false      null\n"
                    + "=   >   <   !   ~   ?   :   ->\n"))
        .containsExactly(
            "ABSTRACT",
            "CONTINUE",
            "FOR",
            "NEW",
            "SWITCH",
            "ASSERT",
            "DEFAULT",
            "IF",
            "PACKAGE",
            "SYNCHRONIZED",
            "BOOLEAN",
            "DO",
            "GOTO",
            "PRIVATE",
            "THIS",
            "BREAK",
            "DOUBLE",
            "IMPLEMENTS",
            "PROTECTED",
            "THROW",
            "BYTE",
            "ELSE",
            "IMPORT",
            "PUBLIC",
            "THROWS",
            "CASE",
            "ENUM",
            "INSTANCEOF",
            "RETURN",
            "TRANSIENT",
            "CATCH",
            "EXTENDS",
            "INT",
            "SHORT",
            "TRY",
            "CHAR",
            "FINAL",
            "INTERFACE",
            "STATIC",
            "VOID",
            "CLASS",
            "FINALLY",
            "LONG",
            "STRICTFP",
            "VOLATILE",
            "CONST",
            "FLOAT",
            "NATIVE",
            "SUPER",
            "WHILE",
            "TRUE",
            "FALSE",
            "NULL",
            "ASSIGN",
            "GT",
            "LT",
            "NOT",
            "TILDE",
            "COND",
            "COLON",
            "ARROW",
            "EOF");
  }

  @Test
  public void nearMissKeywords() {
    lexerComparisonTest(
        "clas classes Class doo iff nul trues instanceOf synchronize synchronizeds \u0100");
  }

  @Test
  public void hexFloat() {
    lexerComparisonTest("0x1.0p31");
    lexerComparisonTest("0x1p31");
  }

  @Test
  public void zeroFloat() {
    lexerComparisonTest("0f");
  }

  @Test
  public void escape() {
    lexerComparisonTest("'\\b'");
    lexerComparisonTest("'\\0'");
    lexerComparisonTest("'\\01'");
    lexerComparisonTest("'\\001'");
  }

  @Test
  public void floatLiteral() {
    lexerComparisonTest(".123321f");
    lexerComparisonTest(".123321F");
    lexerComparisonTest(".123321d");
    lexerComparisonTest(".123321D");
    lexerComparisonTest("0.0e+1f");
    lexerComparisonTest("0.0e-1f");
    lexerComparisonTest(".123321");
  }

  @Test
  public void digitsUnderscore() {
    lexerComparisonTest("123__123______3");
  }

  @Test
  public void moreOperators() {
    lexerComparisonTest("* / %");
  }

  @Test
  public void unusualKeywords() {
    lexerComparisonTest("const goto assert");
  }

  @Test
  public void specialCharLiteral() {
    lexerComparisonTest("'\\013'");
  }

  @Test
  public void stringEscape() {
    lexerComparisonTest("\"asd\\\"dsa\"");
  }

  @Test
  public void blockCommentEndingSlash() {
    lexerComparisonTest("foo /*/*/ bar");
  }

  @Test
  public void unicode() {
    lexerComparisonTest("import pkg\uD800\uDC00.test;");
  }

  @Test
  public void javadocUnicodeEscape() {
    lexerComparisonTest("class {/***/\\u007D;");
  }

  private void lexerComparisonTest(String s) {
    assertThat(lex(s)).containsExactlyElementsIn(JavacLexer.javacLex(s));
  }

  public static List<String> lex(String input) {
    Lexer lexer =
        new StreamLexer(
            new UnicodeEscapePreprocessor(new SourceFile(null, input)), new StringCache());
    List<String> tokens = new ArrayList<>();
    Token token;
    do {
      token = lexer.next();
      TurbineJavadoc javadoc = lexer.javadoc();
      if (javadoc != null) {
        tokens.add(String.format("JAVADOC(%s)", javadoc.docComment()));
      }
      String tokenString =
          switch (token) {
            case IDENT, INT_LITERAL, LONG_LITERAL, FLOAT_LITERAL, DOUBLE_LITERAL ->
                String.format("%s(%s)", token.name(), lexer.stringValue());
            case CHAR_LITERAL, STRING_LITERAL ->
                String.format(
                    "%s(%s)",
                    token.name(), SourceCodeEscapers.javaCharEscaper().escape(lexer.stringValue()));
            default -> token.name();
          };
      tokens.add(tokenString);
    } while (token != Token.EOF);
    return tokens;
  }

  @Test
  public void stripIndent() throws Exception {
    String[] inputs = {
      "",
      "hello",
      "hello\n",
      "\nhello",
      "\n    hello\n    world",
      "\n    hello\n    world\n    ",
      "\n    hello\n    world\n",
      "\n    hello\n     world\n     ",
      "\n    hello\nworld",
      "\n    hello\n     \nworld\n     ",
    };
    Method stripIndent = String.class.getMethod("stripIndent");
    for (String input : inputs) {
      expect.that(StreamLexer.stripIndent(input)).isEqualTo(stripIndent.invoke(input));
    }
  }

  @Test
  public void textBlockNewlineEscapes() throws Exception {
    String input =
        "\"\"\"\n" //
            + "hello\\\n"
            + "hello\\\r"
            + "hello\\\r\n"
            + "\"\"\"";
    lexerComparisonTest(input);
    assertThat(lex(input)).containsExactly("STRING_LITERAL(hellohellohello)", "EOF");
  }

  // Check for EOF when skipping over escapes in text blocks
  @Test
  public void textBlockEOF() {
    String input = "\"\"\"\n\\";
    Lexer lexer =
        new StreamLexer(
            new UnicodeEscapePreprocessor(new SourceFile(null, input)), new StringCache());
    assertThat(lexer.next()).isEqualTo(Token.EOF);
    assertThat(lexer.stringValue()).isEqualTo("\\");
  }

  // Closing """ outdented relative to content lines: per JLS 3.10.6 the
  // closing-delimiter line participates in the min-indent calc even when
  // it's whitespace-only.
  @Test
  public void textBlockOutdentedClosingDelimiter() {
    String input =
        "\"\"\"\n" //
            + "      CONTENT\n"
            + "          INNER\n"
            + "    \"\"\"";
    lexerComparisonTest(input);
    assertThat(lex(input)).containsExactly("STRING_LITERAL(  CONTENT\\n      INNER\\n)", "EOF");
  }

  @Test
  public void markdownJavadoc() {
    assume().that(Runtime.version().feature()).isAtLeast(23);
    String[] inputs = {
      """
      /// hello markdown
      class T {}
      """,
      """
      /// markdown
      ///  javadoc
      class T {}
      """,
      """
      /// markdown
      ///
      ///  javadoc
      class T {}
      """,
      """
      /// markdown
      ///  javadoc
      """,
      """
      /// markdown
      ///  javadoc\
      """,
      """
      /// markdown\
      """,
      """
      /// markdown
      """,
      """
      /// markdown
      // not markdown
      class T {}
      """,
      """
      /// markdown
      /// markdown
      // not markdown
      class T {}
      """,
      """
      /// markdown
      /// markdown
      /=
      """,
      """
      /// markdown
      /// markdown
      /
      """,
      """
      /// markdown
      /=
      """,
      """
      /// markdown
      /
      """,
      """
      /// markdown
      x
      """,
      """
      /// markdown
      /// markdown
      x
      """,
      """
      // not markdown
      """,
      """
      /
      """,
      """
      /=
      """,
      """
      /// markdown
      /**
       * traditional javadoc
       */
      class T {}
      """,
      """
      /// markdown
      /// markdown
      /**
       * traditional javadoc
       */
      class T {}
      """,
      """
      /**
       * traditional javadoc
       */
      /// markdown
      class T {}
      """,
      """
      /**
       * traditional javadoc
       */
      /// markdown
      /// markdown
      class T {}
      """,
    };
    for (String lineEnding : new String[] {"\n", "\r\n", "\r"}) {
      for (String input : inputs) {
        String withLineEnding = input.replace("\n", lineEnding);
        expect
            .withMessage(SourceCodeEscapers.javaCharEscaper().escape(withLineEnding))
            .that(lex(withLineEnding))
            .containsExactlyElementsIn(JavacLexer.javacLex(withLineEnding));
      }
    }
  }

  @Test
  public void traditionalJavadocLineEndings() {
    String[] inputs = {
      """
      /**
       * line 1
       * line 2
       */
      class T {}
      """,
      """
      /**
       * line 1
       * line 2
      */
      class T {}
      """,
    };
    for (String lineEnding : new String[] {"\n", "\r\n", "\r"}) {
      for (String input : inputs) {
        String withLineEnding = input.replace("\n", lineEnding);
        expect
            .withMessage(SourceCodeEscapers.javaCharEscaper().escape(withLineEnding))
            .that(lex(withLineEnding))
            .containsExactlyElementsIn(JavacLexer.javacLex(withLineEnding));
      }
    }
  }

  @Test
  public void identifierAndWhitespaceSlowPaths() {
    // identifiers containing or ending in characters handled by the slow path
    lexerComparisonTest("ab\fcd");
    lexerComparisonTest("a\uD800\uDC00b c");
    lexerComparisonTest("x\u00e9y z");
    lexerComparisonTest("abc");
    // escaped and non-ASCII-fast-path whitespace
    lexerComparisonTest("  \\u0020  x");
    lexerComparisonTest(" \f x");
    // Unicode escapes and identifier-ignorable characters are part of the raw identifier text
    assertThat(lex("a\\u0062c d")).containsExactly("IDENT(a\\u0062c)", "IDENT(d)", "EOF");
    assertThat(lex("a\u0000b c")).containsExactly("IDENT(a\u0000b)", "IDENT(c)", "EOF");
  }

  private static final ImmutableList<String> COMMENT_FAST_PATH_INPUTS =
      ImmutableList.of(
          // line comments, including at the end of the input
          "a//comment\nb //comment",
          "a //",
          "a // x",
          "a //\n",
          "a //\nb",
          "a // x\r\nb // y\r\n",
          "a // x\rb // y\r",
          "a // x\r",
          "a // \u001a\nb",
          "a // \u001a",
          "a // \\\nb",
          // traditional comments and javadoc
          "/*/",
          "a /*/",
          "/**/",
          "a /**/",
          "a /**/ b",
          "a /*/ */ b",
          "a /*/*/ b",
          "a /***/ b",
          "a /****/ b",
          "a /** doc */ b",
          "a /** doc **/ b",
          "a /** doc\r\n * more\r\n */\r\nb",
          "a /* \u001a */ b",
          "a /* \\ */ b",
          "a /** \\*/ b",
          "a /*",
          "a /**",
          "a /** x *",
          "a /* x */",
          "a /** x */",
          "a /* x */\u001a",
          // markdown javadoc
          "/// doc\nclass T {}",
          "/// doc\n/// more\n// not markdown\nclass T {}",
          "/// doc",
          "/// doc\n//",
          // Unicode escapes
          "a // \\u000a b",
          "a // \\u000A b\nc",
          "a // \\u000d b\nc",
          "a /* \\u002a/ b */ c",
          "a /** \\u002a/ b",
          "a /* \\\\u002a/ */ b",
          "a /* \\\\\\u002a/ */ b",
          "a /** x */ \\u0062",
          "a /* x */\\u0062",
          "a /** x */\\u0062",
          "a // x\n\\u0062",
          "a /* x */\\u002f\\u002f y\nb",
          "a /*\\u0036*/ b",
          "a /**\\u0036*/ b",
          "/\\u002a x */ a",
          "/\\u002a\\u002a x */ a",
          "\\u002f\\u002f x\na",
          "a /* \\u0041 */ b",
          // supplementary characters
          "a /* \uD83D\uDE00 */ b",
          "a /*\uD83D\uDE00*/ b",
          "a /* \\\uD83D\uDE00 */ b",
          "a /* \\\\\uD83D\uDE00 */ b",
          "a // \uD83D\uDE00\nb",
          "a //\uD83D\uDE00\nb",
          "a // \uD83D\uDE00");

  @Test
  public void commentFastPaths() {
    for (String input : COMMENT_FAST_PATH_INPUTS) {
      checkCommentFastPaths(SourceFile.fromUtf8(null, () -> input.getBytes(UTF_8)));
    }
    // Malformed UTF-8 surrogate sequences decode to U+FFFD, never unpaired UTF-16 surrogates.
    byte[] malformedUtf8Surrogate =
        new byte[] {'a', ' ', '/', '/', ' ', (byte) 0xED, (byte) 0xA0, (byte) 0x80, '\n', 'b'};
    checkCommentFastPaths(SourceFile.fromUtf8(null, () -> malformedUtf8Surrogate));
  }

  @Test
  public void commentFastPathsTestdata() throws IOException {
    int count = 0;
    for (ClassPath.ResourceInfo resource :
        ClassPath.from(getClass().getClassLoader()).getResources()) {
      String name = resource.getResourceName();
      if (name.startsWith("com/google/turbine/")
          && name.contains("/testdata/")
          && (name.endsWith(".test") || name.endsWith(".input"))) {
        String input = resource.asCharSource(UTF_8).read();
        checkCommentFastPaths(SourceFile.fromUtf8(null, () -> input.getBytes(UTF_8)));
        String crlf = input.replace("\n", "\r\n");
        checkCommentFastPaths(SourceFile.fromUtf8(null, () -> crlf.getBytes(UTF_8)));
        count++;
      }
    }
    assertThat(count).isGreaterThan(100);
  }

  @Test
  public void commentFastPathsTaken() {
    assertThat(commentFastPathCount("a // x\nb")).isEqualTo(1);
    assertThat(commentFastPathCount("a /* x */ b /** y */ c")).isEqualTo(2);
    assertThat(commentFastPathCount("a /* \uD83D\uDE00 */ b // \\ c\n")).isEqualTo(2);
    // CRLF falls back for line comments, still takes fast path for traditional comments
    assertThat(commentFastPathCount("a // x\r\nb /* y */ c")).isEqualTo(1);
    // String-backed SourceFiles may contain unpaired surrogates and fall back
    assertThat(commentFastPathCount(new SourceFile(null, "a // x\nb /* y */ c"))).isEqualTo(0);
    // end of input / unclosed comments
    assertThat(commentFastPathCount("a //")).isEqualTo(0);
    assertThat(commentFastPathCount("a // x")).isEqualTo(0);
    assertThat(commentFastPathCount("a /*/")).isEqualTo(0);
    // markdown javadoc
    assertThat(commentFastPathCount("/// x\na")).isEqualTo(0);
    // backslashes when input may contain Unicode escapes
    assertThat(commentFastPathCount("a /* \\u0041 */ b")).isEqualTo(0);
    assertThat(commentFastPathCount("a // \\u000a b\nc")).isEqualTo(0);
    assertThat(commentFastPathCount("a /* x */ \\u0062")).isEqualTo(1);
    assertThat(commentFastPathCount("a /* x */\\u0062")).isEqualTo(1);
    // supplementary character immediately after comment opener falls back via rawPosition()
    assertThat(commentFastPathCount("a /*\uD83D\uDE00*/ b")).isEqualTo(0);
    assertThat(commentFastPathCount("a //\uD83D\uDE00\nb")).isEqualTo(0);
  }

  private static void checkCommentFastPaths(SourceFile source) {
    assertWithMessage(source.source())
        .that(lexWithPositions(new FastPathCounter(source)))
        .isEqualTo(lexWithPositions(new NoFastPaths(source)));
  }

  private static int commentFastPathCount(String input) {
    return commentFastPathCount(SourceFile.fromUtf8(null, () -> input.getBytes(UTF_8)));
  }

  private static int commentFastPathCount(SourceFile source) {
    FastPathCounter reader = new FastPathCounter(source);
    var _ = lexWithPositions(reader);
    return reader.count;
  }

  private static ImmutableList<Object> lexWithPositions(UnicodeEscapePreprocessor reader) {
    Lexer lexer = new StreamLexer(reader, new StringCache());
    ImmutableList.Builder<Object> result = ImmutableList.builder();
    try {
      Token token;
      do {
        token = lexer.next();
        result.add(token + "@" + lexer.position());
        switch (token) {
          case IDENT,
              CHAR_LITERAL,
              STRING_LITERAL,
              INT_LITERAL,
              LONG_LITERAL,
              FLOAT_LITERAL,
              DOUBLE_LITERAL ->
              result.add(lexer.stringValue());
          default -> {}
        }
        if (lexer.javadoc() != null) {
          result.add(lexer.javadoc());
        }
      } while (token != Token.EOF);
    } catch (TurbineError e) {
      for (TurbineDiagnostic d : e.diagnostics()) {
        result.add(d.kind() + d.args().toString(), d);
      }
    }
    return result.build();
  }

  private static class NoFastPaths extends UnicodeEscapePreprocessor {
    NoFastPaths(SourceFile source) {
      super(source);
    }

    @Override
    boolean skipTraditionalCommentText() {
      return false;
    }

    @Override
    boolean skipLineCommentText() {
      return false;
    }
  }

  private static class FastPathCounter extends UnicodeEscapePreprocessor {
    int count;

    FastPathCounter(SourceFile source) {
      super(source);
    }

    private boolean record(boolean fast) {
      if (fast) {
        count++;
      }
      return fast;
    }

    @Override
    boolean skipTraditionalCommentText() {
      return record(super.skipTraditionalCommentText());
    }

    @Override
    boolean skipLineCommentText() {
      return record(super.skipLineCommentText());
    }
  }
}
