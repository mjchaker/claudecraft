package dev.claudecraft.util;

import java.util.regex.Pattern;

/** Turns model output into text that reads well in Minecraft chat, which renders no markdown. */
public final class ChatText {

    private static final Pattern FENCE = Pattern.compile("(?m)^\\s*```.*$");
    private static final Pattern HEADING = Pattern.compile("(?m)^\\s{0,3}#{1,6}\\s+");
    private static final Pattern RULE = Pattern.compile("(?m)^\\s*([-*_])(\\s*\\1){2,}\\s*$");
    private static final Pattern BULLET = Pattern.compile("(?m)^\\s*[-*\u2022]\\s+");
    private static final Pattern BOLD = Pattern.compile("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1");
    private static final Pattern ITALIC = Pattern.compile("(?<![\\w*])\\*(?=[^\\s*])([^*\\n]+?)(?<=[^\\s*])\\*(?![\\w*])");
    private static final Pattern CODE = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n+");

    private ChatText() {}

    /** Removes markdown markers and blank lines, keeping the words and the line breaks. */
    public static String plain(String text) {
        String s = text.replace("\r", "");
        s = FENCE.matcher(s).replaceAll("");
        s = RULE.matcher(s).replaceAll("");
        s = HEADING.matcher(s).replaceAll("");
        s = BULLET.matcher(s).replaceAll("");
        s = BOLD.matcher(s).replaceAll("$2");
        s = ITALIC.matcher(s).replaceAll("$1");
        s = CODE.matcher(s).replaceAll("$1");
        return BLANK_LINES.matcher(s).replaceAll("\n").trim();
    }
}
