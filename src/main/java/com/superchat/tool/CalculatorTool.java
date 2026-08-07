package com.superchat.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 数学计算工具：手写递归下降解析器求值四则运算表达式。
 * 不依赖任何脚本引擎（JDK 17 已移除 Nashorn），零额外依赖。
 * 正则白名单只允许数字和 + - * / ( ) . 空格，防注入。
 *
 * 参数：{expr: "1+2*3"}
 * 返回：{ok, expr, result}
 */
public class CalculatorTool implements Tool {

    // 安全白名单：只允许数字、运算符、括号、小数点、空格
    private static final Pattern SAFE_EXPR = Pattern.compile("^[0-9+\\-*/().\\s]+$");

    @Override
    public String name() { return "calculator"; }

    @Override
    public String description() {
        return "计算数学表达式。参数: {expr: 表达式}，如 {expr: \"1+2*3\"}。"
                + "支持数字和 + - * / ( ) 运算。返回计算结果。用于需要精确计算的场景，避免 LLM 算术不准。";
    }

    @Override
    public Object execute(Map<String, Object> args) throws Exception {
        String expr = (String) args.get("expr");
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("参数 expr 不能为空");
        }
        expr = expr.trim();
        // 白名单校验：拒绝任何非数字/运算符字符
        if (!SAFE_EXPR.matcher(expr).matches()) {
            throw new IllegalArgumentException("表达式包含非法字符，只允许数字和 + - * / ( )");
        }
        double val = new ExprParser(expr).parse();
        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", true);
        ret.put("expr", expr);
        // 整数结果去掉小数点
        String result = (val == Math.floor(val) && !Double.isInfinite(val))
                ? String.valueOf((long) val)
                : String.valueOf(val);
        ret.put("result", result);
        return ret;
    }

    /**
     * 递归下降算术表达式解析器。
     * 文法：
     *   expr   → term (('+' | '-') term)*
     *   term   → factor (('*' | '/') factor)*
     *   factor → number | '(' expr ')' | ('-' factor)
     */
    private static class ExprParser {
        private final String s;
        private int pos = 0;

        ExprParser(String s) { this.s = s; }

        double parse() {
            double v = expr();
            skipSpace();
            if (pos < s.length()) {
                throw new RuntimeException("未消费的字符: " + s.substring(pos));
            }
            return v;
        }

        private double expr() {
            double v = term();
            while (true) {
                skipSpace();
                if (pos >= s.length()) break;
                char c = s.charAt(pos);
                if (c == '+') { pos++; v += term(); }
                else if (c == '-') { pos++; v -= term(); }
                else break;
            }
            return v;
        }

        private double term() {
            double v = factor();
            while (true) {
                skipSpace();
                if (pos >= s.length()) break;
                char c = s.charAt(pos);
                if (c == '*') { pos++; v *= factor(); }
                else if (c == '/') { pos++; v /= factor(); }
                else break;
            }
            return v;
        }

        private double factor() {
            skipSpace();
            if (pos >= s.length()) throw new RuntimeException("表达式不完整");
            char c = s.charAt(pos);
            if (c == '(') {
                pos++;
                double v = expr();
                skipSpace();
                if (pos >= s.length() || s.charAt(pos) != ')') {
                    throw new RuntimeException("缺少右括号");
                }
                pos++;
                return v;
            }
            if (c == '-') { pos++; return -factor(); }
            if (c == '+') { pos++; return factor(); }
            // 解析数字
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) {
                pos++;
            }
            if (start == pos) {
                throw new RuntimeException("期望数字，但遇到: " + c);
            }
            return Double.parseDouble(s.substring(start, pos));
        }

        private void skipSpace() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }
    }
}
