package com.notify.service;

public enum ReceiptResult {
    UPDATED,          // state changed to DELIVERED or BOUNCED
    ALREADY_APPLIED,  // duplicate receipt: harmless, treated as success
    NOT_FOUND,        // unknown notification id
    INVALID_STATE     // e.g. a receipt for a message that was never sent
}
