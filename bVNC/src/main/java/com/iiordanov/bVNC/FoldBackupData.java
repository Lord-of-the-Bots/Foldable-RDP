package com.iiordanov.bVNC;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.util.Xml;

import com.iiordanov.bVNC.input.AbstractMetaKeyBean;

import net.sqlcipher.database.SQLiteDatabase;

import org.json.JSONObject;
import org.json.JSONTokener;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.iiordanov.bVNC.AbstractConnectionBean.*;

/** Both the old database XML and new backups are additive. Source IDs only identify references. */
final class FoldBackupData {
    private static final String LISTS = MetaList.GEN_TABLE_NAME;
    private static final String KEYS = AbstractMetaKeyBean.GEN_TABLE_NAME;
    private static final String PCS = GEN_TABLE_NAME;
    private static final String RECENT = MostRecentBean.GEN_TABLE_NAME;
    private static final String SENT = SentTextBean.GEN_TABLE_NAME;
    private static final List<String> TABLES = Arrays.asList(LISTS, KEYS, PCS, SENT, RECENT);
    private static final String DRIVE = "foldPhoneDrive";

    private final Map<String, List<ContentValues>> tables = new HashMap<>();
    private final BackupPreferences preferences;
    private final Map<Long, Boolean> drives = new HashMap<>();
    private boolean fullBackup;

    private FoldBackupData(Context context) {
        preferences = new BackupPreferences(context);
    }

    static void export(Context context, SQLiteDatabase db, OutputStream out) throws Exception {
        if (out == null) throw new IOException("Unable to open destination");
        SharedPreferences drives = context.getSharedPreferences(PhoneDrive.PROFILES, 0);
        XmlSerializer xml = Xml.newSerializer();
        xml.setOutput(out, "UTF-8");
        xml.startDocument("UTF-8", true);
        xml.startTag(null, "database").attribute(null, "foldVersion", "1");
        for (String table : TABLES) {
            xml.startTag(null, "table").attribute(null, "table_name", table);
            try (Cursor cursor = db.query(table, null, null, null, null, null, null)) {
                String[] columns = cursor.getColumnNames();
                while (cursor.moveToNext()) {
                    xml.startTag(null, "row");
                    for (int i = 0; i < columns.length; ++i) {
                        if (!cursor.isNull(i)) xml.attribute(null, columns[i], cursor.getString(i));
                    }
                    if (PCS.equals(table)) {
                        String id = cursor.getString(cursor.getColumnIndexOrThrow(GEN_FIELD__ID));
                        xml.attribute(null, DRIVE, "".equals(drives.getString(id, null)) ? "0" : "1");
                    }
                    xml.endTag(null, "row");
                }
            }
            xml.endTag(null, "table");
        }
        xml.startTag(null, "profile").text(BackupPreferences.export(context).toString()).endTag(null, "profile");
        xml.endTag(null, "database");
        xml.endDocument();
        xml.flush();
    }

    static FoldBackupData read(Context context, InputStream in) throws Exception {
        if (in == null) throw new IOException("Unable to open source");
        FoldBackupData data = new FoldBackupData(context);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        int first;
        do {
            reader.mark(1);
            first = reader.read();
        } while (first == 0xfeff || Character.isWhitespace(first));
        reader.reset();
        if (first == '{') {
            StringBuilder contents = new StringBuilder();
            char[] buffer = new char[4096];
            for (int n; (n = reader.read(buffer)) != -1;) contents.append(buffer, 0, n);
            data.readProfile(contents.toString());
        } else {
            data.readDatabase(reader);
        }
        return data;
    }

    private void readProfile(String text) throws Exception {
        JSONTokener input = new JSONTokener(text);
        Object value = input.nextValue();
        if (!(value instanceof JSONObject profile) || input.nextClean() != 0) throw new IOException("Invalid profile");
        preferences.readProfile(profile);
    }

    private void readDatabase(BufferedReader reader) throws Exception {
        XmlPullParser xml = Xml.newPullParser();
        xml.setInput(reader);
        xml.nextTag();
        xml.require(XmlPullParser.START_TAG, null, "database");
        String version = xml.getAttributeValue(null, "foldVersion");
        fullBackup = version != null;
        if (fullBackup && !"1".equals(version)) throw new IOException("Unsupported backup version");
        boolean profileRead = false;
        while (xml.nextTag() == XmlPullParser.START_TAG) {
            if (fullBackup && "profile".equals(xml.getName()) && !profileRead) {
                readProfile(xml.nextText());
                profileRead = true;
                continue;
            }
            xml.require(XmlPullParser.START_TAG, null, "table");
            String name = xml.getAttributeValue(null, "table_name");
            if (!TABLES.contains(name) || tables.containsKey(name)) throw new IOException("Invalid table");
            List<ContentValues> rows = new ArrayList<>();
            Set<Long> identifiers = new HashSet<>();
            while (xml.nextTag() == XmlPullParser.START_TAG) {
                xml.require(XmlPullParser.START_TAG, null, "row");
                ContentValues row = new ContentValues(xml.getAttributeCount());
                for (int i = 0; i < xml.getAttributeCount(); ++i) {
                    row.put(xml.getAttributeName(i), xml.getAttributeValue(i));
                }
                long id = Long.parseLong(row.getAsString(GEN_FIELD__ID));
                if (id <= 0 || !identifiers.add(id)) throw new IOException("Invalid row ID");
                if (PCS.equals(name)) {
                    if (fullBackup) {
                        String drive = row.getAsString(DRIVE);
                        if (!"1".equals(drive) && !"0".equals(drive)) throw new IOException("Missing drive choice");
                        drives.put(id, "1".equals(drive));
                        row.remove(DRIVE);
                    }
                    if ("0".equals(row.getAsString(GEN_FIELD_KEEPRDPGATEWAYPASSWORD)))
                        row.put(GEN_FIELD_RDPGATEWAYPASSWORD, "");
                }
                rows.add(row);
                xml.nextTag();
                xml.require(XmlPullParser.END_TAG, null, "row");
            }
            xml.require(XmlPullParser.END_TAG, null, "table");
            tables.put(name, rows);
        }
        xml.require(XmlPullParser.END_TAG, null, "database");
        while (xml.next() != XmlPullParser.END_DOCUMENT)
            if (xml.getEventType() != XmlPullParser.TEXT || !xml.isWhitespace()) throw new IOException("Trailing data");
        if (!tables.containsKey(PCS) || (fullBackup && (!profileRead || !tables.keySet().containsAll(TABLES))))
            throw new IOException("Incomplete backup");
    }

    boolean profileOnly() {
        return tables.isEmpty();
    }

    /** Validate all column names against the installed schema before starting the transaction. */
    int restore(SQLiteDatabase db) throws IOException {
        for (Map.Entry<String, List<ContentValues>> table : tables.entrySet()) {
            try (Cursor columns = db.query(table.getKey(), null, "1=0", null, null, null, null)) {
                Set<String> allowed = new HashSet<>(Arrays.asList(columns.getColumnNames()));
                for (ContentValues row : table.getValue()) {
                    if (!allowed.containsAll(row.keySet())) throw new IOException("Unknown backup column");
                }
            }
        }
        int count = 0;
        boolean complete = false;
        try {
            db.beginTransaction();
            try {
                if (!profileOnly()) count = insertRows(db);
                preferences.commit();
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            complete = true;
            return count;
        } finally {
            if (!complete) preferences.rollback();
        }
    }

    private static boolean exists(SQLiteDatabase db, String table, String where) {
        try (Cursor rows = db.query(table, new String[]{GEN_FIELD__ID}, where, null, null, null, null)) {
            return rows.moveToFirst();
        }
    }

    private int insertRows(SQLiteDatabase db) throws IOException {
        Map<Long, Long> lists = new HashMap<>(), keys = new HashMap<>(), pcs = new HashMap<>();
        boolean hasTemplate = exists(db, PCS, INVISIBLE_SELECTION);
        boolean hasRecent = exists(db, RECENT, null);
        int count = 0;
        for (String table : TABLES) {
            if (!tables.containsKey(table)) continue;
            for (ContentValues row : tables.get(table)) {
                long oldId = row.getAsLong(GEN_FIELD__ID);
                row.remove(GEN_FIELD__ID);
                if (LISTS.equals(table)) {
                    if (oldId == 1 && "DEFAULT".equals(row.getAsString(MetaList.GEN_FIELD_NAME))
                            && exists(db, LISTS, "_id = 1 AND NAME = 'DEFAULT'")) {
                        lists.put(oldId, 1L);
                        continue;
                    }
                    lists.put(oldId, db.insertOrThrow(table, null, row));
                } else if (KEYS.equals(table)) {
                    remap(row, AbstractMetaKeyBean.GEN_FIELD_METALISTID, lists, 1);
                    keys.put(oldId, db.insertOrThrow(table, null, row));
                } else if (PCS.equals(table)) {
                    boolean hidden = "1".equals(row.getAsString(GEN_FIELD_INVISIBLE));
                    if (hidden && hasTemplate) continue;
                    if (hidden) hasTemplate = true;
                    else ++count;
                    remap(row, GEN_FIELD_METALISTID, lists, 1);
                    remap(row, GEN_FIELD_LAST_META_KEY_ID, keys, 0);
                    row.put(GEN_FIELD_SCREENSHOTFILENAME, Utils.newScreenshotFileName());
                    long id = db.insertOrThrow(table, null, row);
                    pcs.put(oldId, id);
                    if (drives.containsKey(oldId)) preferences.phoneDrive(id, drives.get(oldId));
                } else if (RECENT.equals(table)) {
                    // There is only one most-recent pointer. Keep the local one on merge.
                    Long id = pcs.get(row.getAsLong(MostRecentBean.GEN_FIELD_CONNECTION_ID));
                    if (hasRecent || id == null) continue;
                    row.put(MostRecentBean.GEN_FIELD_CONNECTION_ID, id);
                    db.insertOrThrow(table, null, row);
                    hasRecent = true;
                } else {
                    db.insertOrThrow(table, null, row);
                }
            }
        }
        return count;
    }

    private static void remap(ContentValues row, String name, Map<Long, Long> ids, long fallback) throws IOException {
        if (!row.containsKey(name)) return;
        Long source = row.getAsLong(name);
        if (source == null) throw new IOException("Invalid reference");
        if (source > 0) row.put(name, ids.getOrDefault(source, fallback));
    }
}
