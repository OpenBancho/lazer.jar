package com.osuserverlist.lazer.calculators;

import com.osuserverlist.lazer.models.ScoreRecord;

import java.util.ArrayList;
import java.util.List;

/**
 * Zero-dependency recursive-descent evaluator for {@code achievements.cond} expressions
 * seeded in {@code bancho.jar/sql/base.sql}.
 */
public final class AchievementEvaluator {

    private AchievementEvaluator() {}

    public static boolean matches(String condition, ScoreRecord score, double starRating, int modeVn) {
        if (condition == null || condition.isBlank() || score == null) return false;
        try {
            List<Token> tokens = tokenize(condition);
            Parser parser = new Parser(tokens, score, starRating, modeVn);
            Object val = parser.parseOr();
            return parser.atEnd() && toBool(val);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private enum TokenType {
        NUMBER, STRING, IDENT,
        LPAREN, RPAREN,
        AMP, EQ, NEQ, LT, LTE, GT, GTE,
        AND, OR, NOT, TRUE, FALSE,
        EOF
    }

    private record Token(TokenType type, String text) {}

    private static List<Token> tokenize(String s) {
        List<Token> out = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '(') { out.add(new Token(TokenType.LPAREN, "(")); i++; continue; }
            if (c == ')') { out.add(new Token(TokenType.RPAREN, ")")); i++; continue; }
            if (c == '&') { out.add(new Token(TokenType.AMP, "&")); i++; continue; }
            if (c == '=' && i + 1 < n && s.charAt(i + 1) == '=') { out.add(new Token(TokenType.EQ, "==")); i += 2; continue; }
            if (c == '!' && i + 1 < n && s.charAt(i + 1) == '=') { out.add(new Token(TokenType.NEQ, "!=")); i += 2; continue; }
            if (c == '<') {
                if (i + 1 < n && s.charAt(i + 1) == '=') { out.add(new Token(TokenType.LTE, "<=")); i += 2; }
                else { out.add(new Token(TokenType.LT, "<")); i++; }
                continue;
            }
            if (c == '>') {
                if (i + 1 < n && s.charAt(i + 1) == '=') { out.add(new Token(TokenType.GTE, ">=")); i += 2; }
                else { out.add(new Token(TokenType.GT, ">")); i++; }
                continue;
            }
            if (c == '\'' || c == '"') {
                char quote = c;
                int start = ++i;
                StringBuilder sb = new StringBuilder();
                while (i < n && s.charAt(i) != quote) {
                    if (s.charAt(i) == '\\' && i + 1 < n) {
                        i++;
                    }
                    sb.append(s.charAt(i++));
                }
                if (i >= n) throw new IllegalArgumentException("Unterminated string");
                i++; // closing quote
                out.add(new Token(TokenType.STRING, sb.toString()));
                continue;
            }
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                int start = i;
                while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                out.add(new Token(TokenType.NUMBER, s.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '.')) i++;
                String word = s.substring(start, i);
                TokenType type = switch (word) {
                    case "and" -> TokenType.AND;
                    case "or" -> TokenType.OR;
                    case "not" -> TokenType.NOT;
                    case "true", "True" -> TokenType.TRUE;
                    case "false", "False" -> TokenType.FALSE;
                    default -> TokenType.IDENT;
                };
                out.add(new Token(type, word));
                continue;
            }
            throw new IllegalArgumentException("Unexpected character: " + c);
        }
        out.add(new Token(TokenType.EOF, ""));
        return out;
    }

    private static final class Parser {
        private final List<Token> tokens;
        private final ScoreRecord score;
        private final double sr;
        private final int modeVn;
        private int pos = 0;

        Parser(List<Token> tokens, ScoreRecord score, double sr, int modeVn) {
            this.tokens = tokens;
            this.score = score;
            this.sr = sr;
            this.modeVn = modeVn;
        }

        boolean atEnd() {
            return peek().type == TokenType.EOF;
        }

        private Token peek() {
            return tokens.get(pos);
        }

        private Token next() {
            return tokens.get(pos++);
        }

        Object parseOr() {
            Object left = parseAnd();
            while (peek().type == TokenType.OR) {
                next();
                Object right = parseAnd();
                left = toBool(left) || toBool(right);
            }
            return left;
        }

        private Object parseAnd() {
            Object left = parseNot();
            while (peek().type == TokenType.AND) {
                next();
                Object right = parseNot();
                left = toBool(left) && toBool(right);
            }
            return left;
        }

        private Object parseNot() {
            if (peek().type == TokenType.NOT) {
                next();
                return !toBool(parseNot());
            }
            return parseComparison();
        }

        private Object parseComparison() {
            Object left = parseBitwiseAnd();
            if (!isCompareOp(peek().type)) return left;

            boolean result = true;
            Object prev = left;
            while (isCompareOp(peek().type)) {
                TokenType op = next().type;
                Object right = parseBitwiseAnd();
                if (result && !compare(prev, right, op)) {
                    result = false;
                }
                prev = right;
            }
            return result;
        }

        private Object parseBitwiseAnd() {
            Object left = parsePrimary();
            while (peek().type == TokenType.AMP) {
                next();
                Object right = parsePrimary();
                left = (double) (toLong(left) & toLong(right));
            }
            return left;
        }

        private Object parsePrimary() {
            Token t = next();
            return switch (t.type) {
                case NUMBER -> Double.parseDouble(t.text);
                case STRING -> t.text;
                case TRUE -> Boolean.TRUE;
                case FALSE -> Boolean.FALSE;
                case IDENT -> resolveIdent(t.text);
                case LPAREN -> {
                    Object inner = parseOr();
                    if (next().type != TokenType.RPAREN) {
                        throw new IllegalArgumentException("Expected ')'");
                    }
                    yield inner;
                }
                default -> throw new IllegalArgumentException("Unexpected token: " + t.type);
            };
        }

        private Object resolveIdent(String name) {
            return switch (name) {
                case "score.mods" -> (double) score.mods;
                case "score.sr" -> sr;
                case "score.acc" -> (double) score.acc;
                case "score.max_combo" -> (double) score.maxCombo;
                case "score.perfect" -> score.perfect;
                case "score.grade" -> score.grade != null ? score.grade : "";
                case "score.nmiss" -> (double) score.nmiss;
                case "mode_vn" -> (double) modeVn;
                default -> throw new IllegalArgumentException("Unknown identifier: " + name);
            };
        }

        private static boolean isCompareOp(TokenType t) {
            return t == TokenType.EQ || t == TokenType.NEQ
                    || t == TokenType.LT || t == TokenType.LTE
                    || t == TokenType.GT || t == TokenType.GTE;
        }

        private static boolean compare(Object a, Object b, TokenType op) {
            if (a instanceof String sa && b instanceof String sb) {
                int cmp = sa.compareToIgnoreCase(sb);
                return switch (op) {
                    case EQ -> cmp == 0;
                    case NEQ -> cmp != 0;
                    case LT -> cmp < 0;
                    case LTE -> cmp <= 0;
                    case GT -> cmp > 0;
                    case GTE -> cmp >= 0;
                    default -> false;
                };
            }
            if (a instanceof Boolean ba && b instanceof Boolean bb) {
                return switch (op) {
                    case EQ -> ba == bb;
                    case NEQ -> ba != bb;
                    default -> false;
                };
            }
            double da = toDouble(a);
            double db = toDouble(b);
            return switch (op) {
                case EQ -> da == db;
                case NEQ -> da != db;
                case LT -> da < db;
                case LTE -> da <= db;
                case GT -> da > db;
                case GTE -> da >= db;
                default -> false;
            };
        }
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0.0;
        if (v instanceof String s) return !s.isEmpty();
        return false;
    }

    private static double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof Boolean b) return b ? 1.0 : 0.0;
        throw new IllegalArgumentException("Expected number");
    }

    private static long toLong(Object v) {
        return Math.round(toDouble(v));
    }
}
