package io.github.capsopasme.assistant.translate;

/** The translation so far, at most every ~150 ms while it is being generated. */
oneway interface ITranslatePartial {
    void onPartial(String text);
}
