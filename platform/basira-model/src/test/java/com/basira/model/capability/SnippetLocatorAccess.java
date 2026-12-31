package com.basira.model.capability;

/** 测试用：访问包内的 {@link SnippetLocator}。 */
public final class SnippetLocatorAccess {

    public record Result(String text, int start, int end, boolean exact) {
    }

    private SnippetLocatorAccess() {
    }

    public static Result locate(String text, String hint, int[] subject, int[] object) {
        SnippetLocator.Located l = SnippetLocator.locate(text, hint, subject, object);
        return new Result(l.text(), l.start(), l.end(), l.exact());
    }
}
