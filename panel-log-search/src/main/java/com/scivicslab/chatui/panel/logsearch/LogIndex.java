package com.scivicslab.chatui.panel.logsearch;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.ngram.NGramTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.CodecReader;
import org.apache.lucene.index.CorruptIndexException;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.SerialMergeScheduler;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TieredMergePolicy;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.FieldDoc;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.LockObtainFailedException;
import org.apache.lucene.util.Bits;

import java.io.EOFException;
import java.io.IOException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Lucene index By message searches ({@code LuceneLogSearch_261227_oo01}), in a directory next to the log database.
 *
 * <p>A text is cut into every two characters that follow each other, and a word is found as its pairs in a row. That is
 * the same as looking for the word as a substring, in Japanese too, without a dictionary. The index holds the id of a
 * log entry and not its text, which is read from the database.</p>
 *
 * <p>Nothing tells the index about a new entry: {@link #catchUp} compares it with the database, and is called before each
 * search. How far it got is in the index's own commit, so an interrupted run goes on from there.</p>
 *
 * <p>The files are not forced to the disk: that made a search wait for seconds when the disk was busy, and what is lost
 * can be made again from the database. Only a crash of the machine loses any of it, so the first call after the machine
 * was started reads the index through, and starts anew if it is damaged.</p>
 */
final class LogIndex {

    /** Counted up when what is indexed changes, so that a new version of the panel does not read an old index. */
    private static final int FORMAT = 1;

    private static final String ID = "id";
    private static final String TEXT = "text";

    /** In the commit: the id of the last entry gone through, and when that entry was recorded. */
    private static final String LAST_ID = "last-id";
    private static final String LAST_TIME = "last-time";

    /** In the commit: which start of the machine it was written in. */
    private static final String BOOT = "boot";

    private static final Sort NEWEST_FIRST = new Sort(new SortField(ID, SortField.Type.LONG, true));

    private static final Pattern MODEL_CALL = Pattern.compile("turn\\d+/step\\d+/llm");

    private static final String RESPONSE = "\n\nRESPONSE:\n";

    /** Entries read from the database at a time. */
    private static final int BATCH = 200;

    /** A merge holds up the panel, so none may take more than a few seconds. */
    private static final double LARGEST_MERGE_MB = 100;

    private static final Analyzer PAIRS = new Analyzer() {
        @Override
        protected TokenStreamComponents createComponents(String field) {
            Tokenizer pairs = new NGramTokenizer(2, 2);
            return new TokenStreamComponents(pairs, new LowerCaseFilter(pairs));
        }
    };

    /** How many of the database's {@code entries} are {@code indexed}. */
    record Progress(long indexed, long entries, boolean complete) {
    }

    /** The {@code ids} of the newest matching entries, newest first, and whether there are {@code more}. */
    record Hits(List<Long> ids, boolean more) {
    }

    private record Entries(long count, long lastId) {
    }

    private final Path path;
    private final String boot;

    LogIndex(String jdbcUrl) {
        this(jdbcUrl, currentBoot());
    }

    /** @param boot tells this start of the machine from the others */
    LogIndex(String jdbcUrl, String boot) {
        this.path = pathFor(jdbcUrl);
        this.boot = boot;
    }

    private static String currentBoot() {
        try {
            return Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).strip();
        } catch (IOException e) {
            // Not on Linux: the start of this process has to do, which is checked more often than needed.
            return ProcessHandle.current().info().startInstant().map(String::valueOf).orElse("");
        }
    }

    /** @return the directory of the index: the database's file name with {@code .lucene-<format>} in place of its suffix */
    static Path pathFor(String jdbcUrl) {
        String file = jdbcUrl.replaceFirst("^jdbc:h2:(file:)?", "").replaceFirst(";.*", "");
        return Path.of(file + ".lucene-" + FORMAT);
    }

    /**
     * What is searched of an entry. A request to a model repeats the conversation so far, all of which has entries of its
     * own, so of a call to a model only what the model answered counts.
     */
    static String searchable(String label, String message) {
        if (message == null) return "";
        if (label == null || !MODEL_CALL.matcher(label).matches()) return message;
        int response = message.indexOf(RESPONSE);
        return response < 0 ? message : message.substring(response + RESPONSE.length());
    }

    // ── Following the database ──────────────────────────────────────────────

    /**
     * Indexes the entries added since the last call, and drops those that were deleted.
     *
     * @param c      the log database
     * @param millis about how long it may take; what is left is for the next call
     * @return how far it got
     */
    Progress catchUp(Connection c, long millis) throws SQLException, IOException {
        long deadline = System.nanoTime() + millis * 1_000_000;
        Entries entries = entries(c);
        try (Directory dir = new Unforced(FSDirectory.open(path))) {
            if (!intact(dir)) clear(dir);
            if (DirectoryReader.indexExists(dir)) {
                try (DirectoryReader reader = DirectoryReader.open(dir)) {
                    Map<String, String> commit = reader.getIndexCommit().getUserData();
                    if (boot.equals(commit.get(BOOT)) && reader.numDocs() == entries.count && lastId(commit) == entries.lastId && sameDatabase(c, commit, entries)) {
                        return new Progress(entries.count, entries.count, true);
                    }
                }
            }
            try (IndexWriter writer = openWriter(dir)) {
                return write(c, writer, deadline);
            } catch (LockObtainFailedException | OverlappingFileLockException e) {
                // While the panel is replaced, the old version may still be writing. It is in another class loader, where
                // the lock shows as an overlapping one. What it leaves is for the next call.
                return new Progress(indexed(dir), entries.count, false);
            }
        }
    }

    /** Whether every file is as it was written, which only has to be looked at when the machine was started since. */
    private boolean intact(Directory dir) throws IOException {
        if (!DirectoryReader.indexExists(dir)) return true;
        try (DirectoryReader reader = DirectoryReader.open(dir)) {
            if (boot.equals(reader.getIndexCommit().getUserData().get(BOOT))) return true;
            for (LeafReaderContext leaf : reader.leaves()) ((CodecReader) leaf.reader()).checkIntegrity();
            return true;
        } catch (CorruptIndexException | EOFException | NoSuchFileException e) {
            return false;
        }
    }

    private static void clear(Directory dir) throws IOException {
        for (String file : dir.listAll()) {
            if (!file.equals(IndexWriter.WRITE_LOCK_NAME)) dir.deleteFile(file);
        }
    }

    /** A directory that leaves it to the operating system when its files get to the disk. */
    private static final class Unforced extends FilterDirectory {
        Unforced(Directory files) {
            super(files);
        }

        @Override
        public void sync(Collection<String> names) {
        }

        @Override
        public void syncMetaData() {
        }
    }

    private Progress write(Connection c, IndexWriter writer, long deadline) throws SQLException, IOException {
        Map<String, String> commit = new HashMap<>();
        if (writer.getLiveCommitData() != null) writer.getLiveCommitData().forEach(e -> commit.put(e.getKey(), e.getValue()));
        if (!sameDatabase(c, commit, entries(c))) {
            writer.deleteAll();
            commit.clear();
        }
        boolean complete = add(c, writer, commit, deadline);
        Entries now = entries(c);
        if (complete && writer.getDocStats().numDocs != now.count) dropDeleted(c, writer, lastId(commit));
        commit.put(BOOT, boot);
        writer.setLiveCommitData(commit.entrySet());
        writer.commit();
        return new Progress(writer.getDocStats().numDocs, now.count, complete);
    }

    /** Adds the entries after the last one gone through. Returns false when the time was up before the last of them. */
    private static boolean add(Connection c, IndexWriter writer, Map<String, String> commit, long deadline)
            throws SQLException, IOException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, timestamp, label, message FROM logs WHERE id > ? ORDER BY id LIMIT " + BATCH)) {
            while (true) {
                ps.setLong(1, lastId(commit));
                boolean any = false;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        any = true;
                        long id = rs.getLong("id");
                        writer.addDocument(document(id, searchable(rs.getString("label"), rs.getString("message"))));
                        commit.put(LAST_ID, String.valueOf(id));
                        commit.put(LAST_TIME, String.valueOf(rs.getTimestamp("timestamp")));
                        if (System.nanoTime() > deadline) return false;
                    }
                }
                if (!any) return true;
            }
        }
    }

    private static Document document(long id, String text) {
        Document d = new Document();
        d.add(new NumericDocValuesField(ID, id));
        d.add(new LongPoint(ID, id));
        // The line end gives the last character a pair too, which is what a word of one character is looked up by.
        d.add(new TextField(TEXT, text + "\n", Field.Store.NO));
        return d;
    }

    private static void dropDeleted(Connection c, IndexWriter writer, long lastId) throws SQLException, IOException {
        Set<Long> there = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM logs WHERE id <= ?")) {
            ps.setLong(1, lastId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) there.add(rs.getLong(1));
            }
        }
        List<Long> gone = new ArrayList<>();
        try (DirectoryReader reader = DirectoryReader.open(writer)) {
            for (LeafReaderContext leaf : reader.leaves()) {
                NumericDocValues ids = leaf.reader().getNumericDocValues(ID);
                Bits live = leaf.reader().getLiveDocs();
                while (ids != null && ids.nextDoc() != NumericDocValues.NO_MORE_DOCS) {
                    if ((live == null || live.get(ids.docID())) && !there.contains(ids.longValue())) gone.add(ids.longValue());
                }
            }
        }
        if (!gone.isEmpty()) writer.deleteDocuments(LongPoint.newSetQuery(ID, gone));
    }

    /**
     * Whether the index was made from this database, and not from one that was at the same place before: ids start again
     * from one in a new file.
     */
    private static boolean sameDatabase(Connection c, Map<String, String> commit, Entries entries) throws SQLException {
        if (!commit.containsKey(LAST_ID)) return true;
        try (PreparedStatement ps = c.prepareStatement("SELECT timestamp FROM logs WHERE id = ?")) {
            ps.setLong(1, lastId(commit));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return String.valueOf(rs.getTimestamp(1)).equals(commit.get(LAST_TIME));
            }
        }
        return entries.lastId > lastId(commit);
    }

    private static long lastId(Map<String, String> commit) {
        return Long.parseLong(commit.getOrDefault(LAST_ID, "0"));
    }

    private static Entries entries(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*), MAX(id) FROM logs"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new Entries(rs.getLong(1), rs.getLong(2));
        }
    }

    private static IndexWriter openWriter(Directory dir) throws IOException {
        TieredMergePolicy merges = new TieredMergePolicy();
        merges.setMaxMergedSegmentMB(LARGEST_MERGE_MB);
        // Without a commit on closing, a run that fails leaves the index as it was.
        return new IndexWriter(dir, new IndexWriterConfig(PAIRS).setIndexSort(NEWEST_FIRST).setMergePolicy(merges)
                .setMergeScheduler(new SerialMergeScheduler()).setCommitOnClose(false));
    }

    /** How many entries can be searched now. */
    private static long indexed(Directory dir) throws IOException {
        if (!DirectoryReader.indexExists(dir)) return 0;
        try (DirectoryReader reader = DirectoryReader.open(dir)) {
            return reader.numDocs();
        }
    }

    // ── Searching ───────────────────────────────────────────────────────────

    /**
     * @param words in lower case; an entry has to contain all of them
     * @param limit the most ids to return
     */
    Hits search(List<String> words, int limit) throws IOException {
        BooleanQuery.Builder all = new BooleanQuery.Builder();
        for (String word : words) all.add(query(word), BooleanClause.Occur.FILTER);
        try (Directory dir = FSDirectory.open(path)) {
            if (!DirectoryReader.indexExists(dir)) return new Hits(List.of(), false);
            try (IndexReader reader = DirectoryReader.open(dir)) {
                return search(reader, all.build(), limit);
            }
        }
    }

    private static Hits search(IndexReader reader, Query query, int limit) throws IOException {
        // One over the limit, so that "there are more" is known without counting every match.
        ScoreDoc[] docs = new IndexSearcher(reader).search(query, limit + 1, NEWEST_FIRST).scoreDocs;
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, docs.length); i++) ids.add((Long) ((FieldDoc) docs[i]).fields[0]);
        return new Hits(ids, docs.length > limit);
    }

    private static Query query(String word) throws IOException {
        if (word.codePointCount(0, word.length()) == 1) return new PrefixQuery(new Term(TEXT, word));
        PhraseQuery.Builder pairs = new PhraseQuery.Builder();
        try (TokenStream stream = PAIRS.tokenStream(TEXT, word)) {
            CharTermAttribute pair = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) pairs.add(new Term(TEXT, pair.toString()));
            stream.end();
        }
        return pairs.build();
    }
}
