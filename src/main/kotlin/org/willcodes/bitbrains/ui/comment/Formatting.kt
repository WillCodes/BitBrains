package org.willcodes.bitbrains.ui.comment

/** What becomes of a Markdown text when it is shown formatted. */
internal enum class Formatting {
    /** It reads exactly as written, with the same spaces and line breaks. */
    NONE,

    /** Marks become formatting, or it only has other spaces or line breaks; everything it says can be read, or is the address of a link that is shown on it. */
    WHOLE,

    /** Some of it cannot be read in the formatted text, such as the address of an image, a link nothing uses, one whose text reads as another address than it goes to, or the number of a list's item that is shown with another. */
    PARTLY_HIDDEN,
}
