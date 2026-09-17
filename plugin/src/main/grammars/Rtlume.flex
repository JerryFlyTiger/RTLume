package dev.rtlume.lang;

import com.intellij.lexer.FlexLexer;
import com.intellij.psi.tree.IElementType;
import static dev.rtlume.lang.RtlumeTokenTypes.*;

/*
 * Shared Verilog/SystemVerilog JFlex grammar (M1). One grammar, two default
 * keyword versions: the wrapper (RtlumeLexer.kt) sets the default version at
 * construction time via setLanguageDefault(int); everything else (state
 * machine, keyword stack for `begin_keywords`/`end_keywords`) lives here.
 *
 * See PLAN.md §4 M1 for the getState() bit layout this class exposes via
 * packState()/restoreKeywordState().
 */
%%

%class _RtlumeFlexLexer
%implements FlexLexer
%public
%unicode
%function advance
%type IElementType
%eof{
  return;
%eof}

%state ATTR_STATE
%xstate DEFINE_LINE_STATE
%xstate BASED_VALUE_STATE
%xstate BEGIN_KEYWORDS_ARG_STATE
// Attribute ((* ... *)) opened while inside a `define line: same content
// rules as ATTR_STATE, but "*)" must return to DEFINE_LINE_STATE instead of
// unconditionally to YYINITIAL, so the enclosing define's continuation/
// end-of-line handling isn't lost (PLAN.md §4 M1 review item 3).
%xstate ATTR_STATE_IN_DEFINE

%{
  // ---- keyword-version stack (see RtlumeLexer.kt for the packState() bit layout) ----
  private int languageDefaultVersion = dev.rtlume.lang.RtlumeKeywords.VERILOG_DEFAULT;
  private final int[] keywordStack = new int[4];
  private int keywordStackDepth = 0;

  public void setLanguageDefault(int versionId) {
    this.languageDefaultVersion = versionId;
  }

  private int activeVersion() {
    return keywordStackDepth == 0 ? languageDefaultVersion : keywordStack[keywordStackDepth - 1];
  }

  private void pushKeywords(String versionText) {
    dev.rtlume.lang.KeywordVersion version = dev.rtlume.lang.RtlumeKeywords.versionByDirectiveArgument(versionText);
    // Unknown version string: keep the current set (push a copy of the active version).
    int id = version != null ? version.getId() : activeVersion();
    if (keywordStackDepth < keywordStack.length) {
      keywordStack[keywordStackDepth++] = id;
    }
    // Cap reached: silently ignore the push. The matching `end_keywords` will
    // then underflow-noop instead of popping an unrelated frame (documented
    // in PLAN.md).
  }

  private void popKeywords() {
    if (keywordStackDepth > 0) {
      keywordStackDepth--;
    }
    // Underflow (more `end_keywords` than `begin_keywords`, or popping past
    // the cap above): no-op, stays at whatever is now on top (or default).
  }

  /** Packs {zzLexicalState, keyword stack} into the single int IntelliJ's Lexer#getState() exposes. */
  public int packState() {
    int packed = yystate() & 0x1F;
    packed |= (keywordStackDepth & 0x7) << 5;
    for (int i = 0; i < keywordStackDepth; i++) {
      packed |= (keywordStack[i] & 0xF) << (8 + 4 * i);
    }
    return packed;
  }

  /** Restores the keyword-stack part of a previously packed state. Caller must also call yybegin() with the lexical-state part. */
  public void restoreKeywordState(int packed) {
    int depth = (packed >> 5) & 0x7;
    if (depth > keywordStack.length) {
      depth = keywordStack.length;
    }
    keywordStackDepth = depth;
    for (int i = 0; i < depth; i++) {
      keywordStack[i] = (packed >> (8 + 4 * i)) & 0xF;
    }
  }

  public static int lexicalStateOf(int packed) {
    return packed & 0x1F;
  }

  private static final java.util.Set<String> DIRECTIVE_NAMES = java.util.Set.of(
    "define", "include", "ifdef", "ifndef", "elsif", "else", "endif",
    "timescale", "default_nettype", "resetall", "undef", "undefineall",
    "celldefine", "endcelldefine", "unconnected_drive", "nounconnected_drive",
    "line", "pragma", "begin_keywords", "end_keywords", "__FILE__", "__LINE__"
  );

  private IElementType classifyDirective(CharSequence text) {
    // text includes the leading backtick.
    String name = text.subSequence(1, text.length()).toString();
    return DIRECTIVE_NAMES.contains(name) ? DIRECTIVE : MACRO_USAGE;
  }

  private IElementType classifyWord(CharSequence text) {
    IElementType keyword = dev.rtlume.lang.RtlumeKeywords.lookup(activeVersion(), text);
    return keyword != null ? keyword : IDENTIFIER;
  }
%}

WHITE_SPACE = [ \t\f\r\n]+
LINE_TERMINATOR = \r\n|\r|\n
IDENTIFIER = [a-zA-Z_][a-zA-Z0-9_$]*
SYSTEM_IDENTIFIER = \$[a-zA-Z_][a-zA-Z0-9_$]*
ESCAPED_IDENTIFIER = \\[^ \t\f\r\n]+
DIRECTIVE_OR_MACRO = `[a-zA-Z_][a-zA-Z0-9_$]*

DECIMAL_DIGITS = [0-9][0-9_]*
REAL_NUMBER = ({DECIMAL_DIGITS}\.{DECIMAL_DIGITS}([eE][+-]?{DECIMAL_DIGITS})?)|({DECIMAL_DIGITS}[eE][+-]?{DECIMAL_DIGITS})
TIME_UNIT = s|ms|us|ns|ps|fs
TIME_LITERAL = ({REAL_NUMBER}|{DECIMAL_DIGITS}){TIME_UNIT}
BASED_VALUE_CHARS = [0-9a-fA-FxXzZ?_]+

/*
 * Comments and strings MUST be single whole-token regexes, not built up via
 * JFlex states with non-returning "accumulate, then return later" actions.
 * That idiom is broken with this skeleton: getTokenStart()/getTokenEnd()
 * are `final` in idea-flex.skeleton and derive from zzStartRead, which the
 * generated core resets to the current position at the *top of every* outer
 * yylex() loop iteration -- including iterations whose action doesn't
 * return a token. A non-returning "keep consuming" action therefore starts
 * a *new* zzStartRead on the next iteration, silently discarding everything
 * matched so far; the token you eventually return only spans its last
 * fragment. (Found via the OOM/looping-forever bugs this caused during M1
 * development: with the token span wrong, the "unterminated" `<<EOF>>`
 * action kept re-firing every advance() call, since it never made progress.)
 * A single regex, by contrast, walks its whole match through JFlex's inner
 * per-character loop before any action runs, so zzStartRead is untouched.
 */
BLOCK_COMMENT_BODY = ([^*]|\*+[^*/])*
BLOCK_COMMENT_TERMINATED = "/*" {BLOCK_COMMENT_BODY} \*+ "/"
BLOCK_COMMENT_UNTERMINATED = "/*" {BLOCK_COMMENT_BODY} \**

/* The bare "\\" alternative (in addition to "\\." and the two line-continuation
   forms) exists so a lone trailing backslash right at EOF/EOL -- nothing left
   to escape -- is still absorbed into the string body instead of falling out
   as its own BAD_CHARACTER token afterwards (review item 6). It never changes
   behavior when more input follows: longest-match still prefers "\\." or the
   continuation forms whenever they can consume more than the bare backslash. */
STRING_BODY = ([^\\\"\r\n]|\\.|\\\r\n|\\\n|\\)*
STRING_TERMINATED = \" {STRING_BODY} \"
STRING_UNTERMINATED = \" {STRING_BODY}

TRIPLE_STRING_BODY = ([^\"]|\"{1,2}[^\"])*
TRIPLE_STRING_TERMINATED = \"\"\" {TRIPLE_STRING_BODY} \"\"\"
TRIPLE_STRING_UNTERMINATED = \"\"\" {TRIPLE_STRING_BODY} \"{0,2}

%%

/* ---- (* attribute *) vs @(*) wildcard: an empty-looking "(*...)" (only whitespace
   then ')' or another '*' immediately follows the closing) is the @(*) sensitivity
   list wildcard, not an attribute. Checked first so it wins the length tie. ---- */
<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> "(*" / \s*\) {
  yypushback(1);
  return LPAREN;
}

<YYINITIAL, ATTR_STATE, BEGIN_KEYWORDS_ARG_STATE> {
  {WHITE_SPACE} { return WHITE_SPACE; }
}

/* DEFINE_LINE_STATE and ATTR_STATE_IN_DEFINE deliberately do NOT share the
   rule above: that rule's {WHITE_SPACE} pattern also matches \r\n, and since
   both of these states must exit (or, for ATTR_STATE_IN_DEFINE, unwind the
   whole define) on a real (non-escaped) line terminator, having both rules
   active in these states would let the shared whitespace rule win the
   longest-match tie against the exit rule below (same length, but declared
   first) -- the state would then never leave. Keep whitespace handling here
   local to each state instead. */
<DEFINE_LINE_STATE> {
  [ \t\f]+ { return WHITE_SPACE; }
  \\\r\n|\\\n { return MACRO_LINE_CONTINUATION; }
  {LINE_TERMINATOR} { yybegin(YYINITIAL); yypushback(yylength()); }
}

/* A macro definition ends at an unescaped newline even inside an unclosed
   attribute (PLAN.md §4 M1 review round 2 fix 1): an unterminated "(* ... "
   inside a `define must not swallow real code that follows on later lines.
   So this state exits straight back to YYINITIAL on a real line terminator,
   the same way DEFINE_LINE_STATE does, rather than waiting for a "*)" that
   may never come. */
<ATTR_STATE_IN_DEFINE> {
  [ \t\f]+ { return WHITE_SPACE; }
  \\\r\n|\\\n { return MACRO_LINE_CONTINUATION; }
  {LINE_TERMINATOR} { yybegin(YYINITIAL); yypushback(yylength()); }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> {
  "//" [^\r\n]* { return LINE_COMMENT; }

  // Order matters only for readability here: the two patterns can never tie
  // in length on the same input (see the comment by BLOCK_COMMENT_BODY), so
  // whichever is longer always wins regardless of declaration order.
  {BLOCK_COMMENT_TERMINATED} { return BLOCK_COMMENT; }
  {BLOCK_COMMENT_UNTERMINATED} { return BLOCK_COMMENT; }

  {TRIPLE_STRING_TERMINATED} { return STRING; }
  {TRIPLE_STRING_UNTERMINATED} { return STRING; }

  {STRING_TERMINATED} { return STRING; }
  {STRING_UNTERMINATED} { return STRING; }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> {
  "`begin_keywords" { yybegin(BEGIN_KEYWORDS_ARG_STATE); return DIRECTIVE; }
  "`end_keywords" { popKeywords(); return DIRECTIVE; }
  "`define" { yybegin(DEFINE_LINE_STATE); return DIRECTIVE; }
  {DIRECTIVE_OR_MACRO} { return classifyDirective(yytext()); }
}

<BEGIN_KEYWORDS_ARG_STATE> {
  \"[^\"\r\n]*\" {
    CharSequence text = yytext();
    pushKeywords(text.subSequence(1, text.length() - 1).toString());
    yybegin(YYINITIAL);
    return STRING;
  }
  [^] { yybegin(YYINITIAL); yypushback(yylength()); }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> {
  "'{" { return ASSIGNMENT_PATTERN_START; }
  "'(" { return CAST_APOSTROPHE; }
  /* Not followed by an identifier char (the common case, and the only one the
     LRM actually allows): '0 '1 'x 'z 'X 'Z stand alone. If more identifier
     characters follow (not legal SystemVerilog, e.g. "'1abc"), we still lex
     the literal and let "abc" fall out as a separate IDENTIFIER -- documented
     limitation in PLAN.md, no known real input exercises this. */
  \'[01xXzZ] { return UNBASED_UNSIZED_LITERAL; }
  \'[sS]?[bBoOdDhH] { yybegin(BASED_VALUE_STATE); return BASE_SPECIFIER; }
}

<BASED_VALUE_STATE> {
  [ \t\f\r\n]+ { return WHITE_SPACE; }
  {BASED_VALUE_CHARS} { yybegin(YYINITIAL); return NUMBER; }
  [^] { yybegin(YYINITIAL); yypushback(yylength()); }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> {
  "1step" { return NUMBER; }
  {TIME_LITERAL} { return NUMBER; }
  {REAL_NUMBER} { return NUMBER; }
  {DECIMAL_DIGITS} { return NUMBER; }

  {ESCAPED_IDENTIFIER} { return ESCAPED_IDENTIFIER; }
  {SYSTEM_IDENTIFIER} { return SYSTEM_IDENTIFIER; }
  {IDENTIFIER} { return classifyWord(yytext()); }

  /* An attribute opened while inside a `define line must come back to
     DEFINE_LINE_STATE (not YYINITIAL) when it closes, so the define's own
     continuation/end-of-line rules still apply afterwards (review item 3). */
  "(*" {
    yybegin(yystate() == DEFINE_LINE_STATE || yystate() == ATTR_STATE_IN_DEFINE ? ATTR_STATE_IN_DEFINE : ATTR_STATE);
    return ATTR_START;
  }
}

<ATTR_STATE> {
  "*)" { yybegin(YYINITIAL); return ATTR_END; }
}

<ATTR_STATE_IN_DEFINE> {
  "*)" { yybegin(DEFINE_LINE_STATE); return ATTR_END; }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE> {
  "("  { return LPAREN; }
  ")"  { return RPAREN; }
  "["  { return LBRACKET; }
  "]"  { return RBRACKET; }
  "{"  { return LBRACE; }
  "}"  { return RBRACE; }

  "<<<=" { return OPERATOR; }
  ">>>=" { return OPERATOR; }
  "<<<"  { return OPERATOR; }
  ">>>"  { return OPERATOR; }
  "<<="  { return OPERATOR; }
  ">>="  { return OPERATOR; }
  "<<"   { return OPERATOR; }
  ">>"   { return OPERATOR; }
  "==="  { return OPERATOR; }
  "!=="  { return OPERATOR; }
  "==?"  { return OPERATOR; }
  "!=?"  { return OPERATOR; }
  "=="   { return OPERATOR; }
  "!="   { return OPERATOR; }
  "->>"  { return OPERATOR; }
  "->"   { return OPERATOR; }
  "<->"  { return OPERATOR; }
  "|->"  { return OPERATOR; }
  "|=>"  { return OPERATOR; }
  "##"   { return OPERATOR; }
  "#-#"  { return OPERATOR; }
  "#=#"  { return OPERATOR; }
  "#"    { return OPERATOR; }
  "::"   { return OPERATOR; }
  ":="   { return OPERATOR; }
  ":/"   { return OPERATOR; }
  ":"    { return OPERATOR; }
  ".*"   { return OPERATOR; }
  "."    { return OPERATOR; }
  ","    { return OPERATOR; }
  ";"    { return OPERATOR; }
  "+:"   { return OPERATOR; }
  "-:"   { return OPERATOR; }
  "+/-"  { return OPERATOR; }
  "+%-"  { return OPERATOR; }
  "++"   { return OPERATOR; }
  "--"   { return OPERATOR; }
  "+="   { return OPERATOR; }
  "-="   { return OPERATOR; }
  "*="   { return OPERATOR; }
  "/="   { return OPERATOR; }
  "&="   { return OPERATOR; }
  "|="   { return OPERATOR; }
  "%="   { return OPERATOR; }
  "^="   { return OPERATOR; }
  "**"   { return OPERATOR; }
  "*>"   { return OPERATOR; }
  "+"    { return OPERATOR; }
  "-"    { return OPERATOR; }
  "*"    { return OPERATOR; }
  "/"    { return OPERATOR; }
  "%"    { return OPERATOR; }
  "~&"   { return OPERATOR; }
  "~|"   { return OPERATOR; }
  "~^"   { return OPERATOR; }
  "~"    { return OPERATOR; }
  "^~"   { return OPERATOR; }
  "^"    { return OPERATOR; }
  "&&&"  { return OPERATOR; }
  "&&"   { return OPERATOR; }
  "&"    { return OPERATOR; }
  "||"   { return OPERATOR; }
  "|"    { return OPERATOR; }
  "<="   { return OPERATOR; }
  "<"    { return OPERATOR; }
  ">="   { return OPERATOR; }
  ">"    { return OPERATOR; }
  "=>"   { return OPERATOR; }
  "="    { return OPERATOR; }
  "!"    { return OPERATOR; }
  "?"    { return OPERATOR; }
  "@@"   { return OPERATOR; }
  "@"    { return OPERATOR; }
  "$"    { return OPERATOR; }
}

<YYINITIAL, ATTR_STATE, DEFINE_LINE_STATE, ATTR_STATE_IN_DEFINE, BASED_VALUE_STATE, BEGIN_KEYWORDS_ARG_STATE> [^] { return BAD_CHARACTER; }
