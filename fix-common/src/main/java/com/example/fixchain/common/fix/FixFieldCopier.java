package com.example.fixchain.common.fix;

import quickfix.FieldMap;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.field.Account;
import quickfix.field.Currency;
import quickfix.field.ExDestination;
import quickfix.field.HandlInst;
import quickfix.field.MaxFloor;
import quickfix.field.MinQty;
import quickfix.field.NoPartyIDs;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.Price;
import quickfix.field.SecurityID;
import quickfix.field.SecurityIDSource;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Utility to "echo" the order-attribute tags from a request (e.g. NewOrderSingle /
 * CancelReplace) into an ExecutionReport, without blindly copying the whole message.
 *
 * <p>Because every FIX field is transmitted as a string, flat fields can be copied safely
 * with {@code getString(tag)} / {@code setString(tag, value)} - no need to instantiate the
 * concrete field types. Header/trailer and execution-specific fields are deliberately NOT in
 * the whitelist. Repeating groups (like NoPartyIDs) are copied group-aware.</p>
 */
public final class FixFieldCopier {

    /** Flat "order attribute" tags typically echoed on an ExecutionReport. */
    public static final int[] ORDER_ATTRIBUTE_TAGS = new int[]{
            Account.FIELD,          // 1
            Currency.FIELD,         // 15
            SecurityIDSource.FIELD, // 22
            OrderQty.FIELD,         // 38
            OrdType.FIELD,          // 40
            Price.FIELD,            // 44
            SecurityID.FIELD,       // 48
            Symbol.FIELD,           // 55
            TimeInForce.FIELD,      // 59
            HandlInst.FIELD,        // 21
            MinQty.FIELD,           // 110
            MaxFloor.FIELD,         // 111
            ExDestination.FIELD,    // 100
            Side.FIELD              // 54
    };

    /**
     * The subset of {@link #ORDER_ATTRIBUTE_TAGS} that the gateway's authoritative order does NOT
     * already keep as a typed column (Symbol/Side/OrdType/OrderQty/Price are typed). These are the
     * "common" flat tags of a NewOrderSingle(35=D) that would otherwise be lost when the gateway
     * rebuilds the outbound order, so they are stashed on the order and replayed onto the
     * client-facing ExecutionReport(35=8).
     */
    public static final int[] COMMON_ATTRIBUTE_TAGS = new int[]{
            Account.FIELD,          // 1
            Currency.FIELD,         // 15
            HandlInst.FIELD,        // 21
            SecurityIDSource.FIELD, // 22
            SecurityID.FIELD,       // 48
            TimeInForce.FIELD,      // 59
            ExDestination.FIELD,    // 100
            MinQty.FIELD,           // 110
            MaxFloor.FIELD          // 111
    };

    private FixFieldCopier() {
    }

    /** Copy the default order-attribute whitelist from source to target (only if present). */
    public static void copyOrderAttributes(FieldMap source, FieldMap target) {
        copyFields(source, target, ORDER_ATTRIBUTE_TAGS);
        copyPartyIds(source, target);
    }

    /**
     * Pull the {@link #COMMON_ATTRIBUTE_TAGS} present on {@code source} into a tag->string map so
     * they can be persisted on the authoritative order and later replayed. Returns a mutable map
     * (possibly empty, never {@code null}) keyed by the tag number as a string.
     */
    public static Map<String, String> extractCommonFields(FieldMap source) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int tag : COMMON_ATTRIBUTE_TAGS) {
            if (source.isSetField(tag)) {
                try {
                    out.put(Integer.toString(tag), source.getString(tag));
                } catch (FieldNotFound ignored) {
                    // isSetField guarded this; ignore defensively
                }
            }
        }
        return out;
    }

    /** Replay a previously {@link #extractCommonFields(FieldMap) extracted} map onto a target. */
    public static void applyCommonFields(Map<String, String> fields, FieldMap target) {
        if (fields == null || fields.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> e : fields.entrySet()) {
            try {
                target.setString(Integer.parseInt(e.getKey()), e.getValue());
            } catch (NumberFormatException ignored) {
                // skip any non-numeric key defensively
            }
        }
    }

    /** Copy an explicit list of flat tags, string-to-string, skipping ones not set on source. */
    public static void copyFields(FieldMap source, FieldMap target, int... tags) {
        for (int tag : tags) {
            if (source.isSetField(tag)) {
                try {
                    target.setString(tag, source.getString(tag));
                } catch (FieldNotFound ignored) {
                    // isSetField guarded this; ignore defensively
                }
            }
        }
    }

    /** Example of a repeating-group copy: NoPartyIDs(453) and its entries. */
    public static void copyPartyIds(FieldMap source, FieldMap target) {
        if (!source.hasGroup(NoPartyIDs.FIELD)) {
            return;
        }
        int count;
        try {
            count = source.getInt(NoPartyIDs.FIELD);
        } catch (FieldNotFound e) {
            return;
        }
        for (int i = 1; i <= count; i++) {
            Group src = new Group(NoPartyIDs.FIELD, quickfix.field.PartyID.FIELD);
            try {
                source.getGroup(i, src);
            } catch (FieldNotFound e) {
                continue;
            }
            Group dst = new Group(NoPartyIDs.FIELD, quickfix.field.PartyID.FIELD);
            for (Iterator<quickfix.Field<?>> it = src.iterator(); it.hasNext(); ) {
                quickfix.Field<?> f = it.next();
                dst.setString(f.getField(), String.valueOf(f.getObject()));
            }
            target.addGroup(dst);
        }
    }
}
