package forge.screens.workshop.controllers;

import forge.gui.framework.ICDoc;
import forge.screens.workshop.LintText;
import forge.screens.workshop.views.VCardProblems;

/** Shows each lint of the card script, and turns clicks on a finding into a jump or a fix. */
public enum CCardProblems implements ICDoc {
    SINGLETON_INSTANCE;

    CCardProblems() {
        final VCardProblems view = VCardProblems.SINGLETON_INSTANCE;
        view.setOnLine(CCardScript.SINGLETON_INSTANCE::goToLine);
        view.setOnFix((index, f) -> CCardScript.SINGLETON_INSTANCE.replaceInLine(f.line(), LintText.target(f), LintText.suggestion(f)));
        CCardScript.SINGLETON_INSTANCE.addLintListener(view::show);
    }

    @Override
    public void register() {
    }

    @Override
    public void initialize() {
    }

    @Override
    public void update() {
    }
}
