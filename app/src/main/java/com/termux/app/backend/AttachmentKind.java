package com.termux.app.backend;

/**
 * Attachment file kinds the composer can stage (#22), matched to what
 * a model can read: UTF-8 text always, images and PDFs only for models
 * whose catalog entry advertises those input modalities.
 */
public enum AttachmentKind {
    TEXT,
    IMAGE,
    PDF
}
