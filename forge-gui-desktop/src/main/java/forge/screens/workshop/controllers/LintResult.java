package forge.screens.workshop.controllers;

import java.util.List;

import forge.gui.card.CardScriptLinter.Finding;

/** The findings for one version of the script; {@code scanned} is false while only declarations are checked. */
public record LintResult(String text, List<Finding> findings, boolean scanned) { }
