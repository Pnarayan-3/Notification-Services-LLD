package com.notify.template;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces {{name}} placeholders. A missing variable is an error, never a silent blank. */
public final class TemplateEngine {
    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}");

    public RenderedMessage render(Template template, Map<String, String> params) {
        return new RenderedMessage(fill(template.subject(), params, template.id()),
                                   fill(template.body(), params, template.id()));
    }

    private String fill(String text, Map<String, String> params, String templateId) {
        Matcher m = VAR.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = params.get(m.group(1));
            if (value == null) {
                throw new TemplateException("Missing variable '" + m.group(1) + "' for template " + templateId);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }
}
