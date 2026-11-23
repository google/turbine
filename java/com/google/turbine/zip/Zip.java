/*
 * Copyright 2017 Google Inc. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.turbine.zip;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Supplier;
import com.google.common.primitives.UnsignedInts;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOError;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.Objects;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;
import org.jspecify.annotations.Nullable;

/**
 * A fast, minimal, and somewhat garbage zip implementation. This exists because graal <a
 * href="http://mail.openjdk.java.net/pipermail/graal-dev/2017-August/005039.html">doesn't yet
 * support</a> {@link java.util.zip.ZipFile}, and {@link java.util.zip.ZipInputStream} doesn't have
 * the performance we'd like (*). If you're reading this, you almost certainly want {@code ZipFile}
 * instead.
 *
 * <p>If you're reading this because you're fixing a bug, sorry.
 *
 * <p>(*) A benchmark that iterates over all of the entries in rt.jar takes 6.97ms to run with this
 * implementation and 202.99ms with ZipInputStream. (Those are averages across 100 reps, and I
 * verified they're doing the same work.) This is likely largely due to ZipInputStream reading the
 * entire file from the beginning to scan the local headers, whereas this implementation (and
 * ZipFile) only read the central directory. Iterating over the entries (but not reading the data)
 * is an interesting benchmark because we typically only read ~10% of the compile-time classpath, so
 * most time is spent just scanning entry names. And rt.jar is an interesting test case because
 * every compilation has to read it, and it dominates the size of the classpath for small
 * compilations.
 *
 * <p>Implementation notes:
 *
 * <ul>
 *   <li>Leading garbage may be supported, since the archive is read backwards using the central
 *       directory. Archives modified with zip -A may not be supported. Trailing garbage is not
 *       supported.
 *   <li>UTF-8 is the only supported encoding.
 *   <li>STORED and DEFLATE are the only supported compression methods.
 *   <li>Zip files larger than Integer.MAX_VALUE bytes are not supported.
 *   <li>The only supported ZIP64 field is ENDTOT. This implementation assumes that the ZIP64 end
 *       header is present only if ENDTOT in EOCD header is 0xFFFF.
 * </ul>
 */
public final class Zip {

  static final int ZIP64_ENDSIG = 0x06064b50;
  static final int ZIP64_LOCSIG = 0x07064b50;

  static final int LOCHDR = 30; // LOC header size
  static final int CENHDR = 46; // CEN header size
  static final int ENDHDR = 22; // END header size
  static final int ZIP64_LOCHDR = 20; // ZIP64 end locator header size
  static final int ZIP64_ENDHDR = 56; // ZIP64 end header size

  static final int ENDTOT = 10; // total number of entries
  static final int ENDSIZ = 12; // central directory size in bytes
  static final int ENDOFF = 16; // central directory offset
  static final int ENDCOM = 20; // zip file comment length

  static final int CENHOW = 10; // compression method
  static final int CENLEN = 24; // uncompressed size
  static final int CENSIZ = 20; // compressed size
  static final int CENNAM = 28; // filename length
  static final int CENEXT = 30; // extra field length
  static final int CENCOM = 32; // comment length
  static final int CENOFF = 42; // LOC header offset

  static final int LOCEXT = 28; // extra field length

  static final int ZIP64_ENDSIZ = 40; // central directory size in bytes

  static final int ZIP64_MAGICCOUNT = 0xFFFF;

  static final long ZIP64_MAGICVAL = 0xFFFFFFFFL;

  /**
   * Threshold in bytes below which reads use positional I/O ({@code pread64}) into heap buffers
   * rather than memory-mapping ({@code mmap}).
   *
   * <p>Memory-mapping small regions incurs overhead from creating virtual memory areas (VMAs), page
   * table manipulation, and kernel lock contention ({@code mmap_lock}) during concurrent classpath
   * scanning across large numbers of JAR files. 64 KiB covers nearly all class files and central
   * directory headers while remaining well below GC humongous allocation thresholds.
   */
  private static final int MMAP_THRESHOLD = 64 * 1024;

  private static ByteBuffer readFully(FileChannel chan, long offset, int length)
      throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(length);
    long pos = offset;
    while (buf.hasRemaining()) {
      int read = chan.read(buf, pos);
      if (read == -1) {
        throw new ZipException("unexpected EOF");
      }
      pos += read;
    }
    return buf.flip().order(ByteOrder.LITTLE_ENDIAN);
  }

  /**
   * Reads or memory-maps a slice of the channel. For small regions (less than {@value
   * #MMAP_THRESHOLD} bytes), positional reads into heap buffers are preferred over memory-mapping
   * to avoid virtual memory area (VMA) allocation overhead and page table / mmap_lock contention.
   */
  private static ByteBuffer mapOrRead(FileChannel chan, long offset, long length)
      throws IOException {
    if (length < MMAP_THRESHOLD) {
      return readFully(chan, offset, (int) length);
    }
    return chan.map(MapMode.READ_ONLY, offset, length).order(ByteOrder.LITTLE_ENDIAN);
  }

  /** Iterates over a zip archive. */
  static class ZipIterator implements Iterator<Entry> {

    /** A reader for the backing storage. */
    private final FileChannel chan;

    private final Path path;
    private int cdindex = 0;
    private final ByteBuffer cd;

    ZipIterator(Path path, FileChannel chan, ByteBuffer cd) {
      this.path = path;
      this.chan = chan;
      this.cd = cd;
    }

    @Override
    public boolean hasNext() {
      return cdindex < cd.limit();
    }

    /** Returns a {@link Entry} for the current CEN entry. */
    @Override
    public Entry next() {
      // TODO(cushon): technically we're supposed to throw NSEE
      checkSignature(path, cd, cdindex, 1, 2, "CENSIG");
      int nameLength = cd.getChar(cdindex + CENNAM);
      int extLength = cd.getChar(cdindex + CENEXT);
      int commentLength = cd.getChar(cdindex + CENCOM);
      Entry entry = new Entry(path, chan, cd, cdindex);
      cdindex += CENHDR + nameLength + extLength + commentLength;
      return entry;
    }

    public static String string(ByteBuffer buf, int offset, int length) {
      // TODO: cushon - switch to MemorySegment#getString on JDK 27(?)+
      // MemorySegment.ofBuffer(buf).getString(offset, UTF_8, length);
      if (buf.hasArray()) {
        return new String(buf.array(), buf.arrayOffset() + offset, length, UTF_8);
      }
      byte[] bytes = new byte[length];
      buf.get(offset, bytes, 0, length);
      return new String(bytes, UTF_8);
    }
  }

  /** Provides an {@link Iterable} of {@link Entry} over a zip archive. */
  public static class ZipIterable implements Iterable<Entry>, Closeable {

    private final Path path;
    private final FileChannel chan;
    private final ByteBuffer cd;

    public ZipIterable(Path path) throws IOException {
      this.path = path;
      this.chan = FileChannel.open(path, StandardOpenOption.READ);
      // Locate the EOCD
      long size = chan.size();
      if (size < ENDHDR) {
        throw new ZipException("invalid zip archive");
      }
      long eocdOffset = size - ENDHDR;
      ByteBuffer eocd = readFully(chan, eocdOffset, ENDHDR);
      int index = 0;
      int commentSize = 0;
      if (!isSignature(eocd, 0, 5, 6)) {
        // The archive may contain a zip file comment; keep looking for the EOCD.
        long start = Math.max(0, size - ENDHDR - 0xFFFF);
        eocd = readFully(chan, start, (int) (size - start));
        index = (int) ((size - start) - ENDHDR);
        while (index > 0) {
          index--;
          eocd.position(index);
          if (isSignature(eocd, index, 5, 6)) {
            commentSize = (int) ((size - start) - ENDHDR) - index;
            eocdOffset = start + index;
            break;
          }
        }
      }
      checkSignature(path, eocd, index, 5, 6, "ENDSIG");
      int totalEntries = eocd.getChar(index + ENDTOT);
      long cdsize = UnsignedInts.toLong(eocd.getInt(index + ENDSIZ));
      long cdoffset = UnsignedInts.toLong(eocd.getInt(index + ENDOFF));
      int actualCommentSize = eocd.getChar(index + ENDCOM);
      if (commentSize != actualCommentSize) {
        throw new ZipException(
            String.format(
                "zip file comment length was %d, expected %d", commentSize, actualCommentSize));
      }
      // If zip64 sentinal values are present, check if the archive has a zip64 EOCD locator.
      if (totalEntries == ZIP64_MAGICCOUNT
          || cdsize == ZIP64_MAGICVAL
          || cdoffset == ZIP64_MAGICVAL) {
        // Check for a zip64 EOCD at a fixed offset, without a zip64 extensible data sector.
        long zip64eocdOffset = size - ENDHDR - ZIP64_LOCHDR - ZIP64_ENDHDR;
        // Note that zip reading is necessarily best-effort, since an archive could contain 0xFFFF
        // entries and the last entry's data could contain a ZIP64_ENDSIG. Some implementations
        // read the full EOCD records and compare them.
        long zip64cdsize = zip64cdsize(chan, zip64eocdOffset);
        if (zip64cdsize != -1) {
          eocdOffset = zip64eocdOffset;
          cdsize = zip64cdsize;
        } else {
          // If we couldn't find a zip64 EOCD at a fixed offset, either it doesn't exist
          // or there was a zip64 extensible data sector, so try going through the
          // locator. This approach doesn't work if data was prepended to the archive
          // without updating the offset in the locator.
          ByteBuffer zip64loc = readFully(chan, size - ENDHDR - ZIP64_LOCHDR, ZIP64_LOCHDR);
          if (zip64loc.getInt(0) == ZIP64_LOCSIG) {
            zip64eocdOffset = zip64loc.getLong(8);
            zip64cdsize = zip64cdsize(chan, zip64eocdOffset);
            if (zip64cdsize != -1) {
              eocdOffset = zip64eocdOffset;
              cdsize = zip64cdsize;
            }
          }
        }
      }
      this.cd = mapOrRead(chan, eocdOffset - cdsize, cdsize);
    }

    static long zip64cdsize(FileChannel chan, long eocdOffset) throws IOException {
      if (eocdOffset < 0 || eocdOffset + ZIP64_ENDHDR > chan.size()) {
        return -1;
      }
      ByteBuffer zip64eocd = readFully(chan, eocdOffset, ZIP64_ENDHDR);
      if (zip64eocd.getInt(0) == ZIP64_ENDSIG) {
        return zip64eocd.getLong(ZIP64_ENDSIZ);
      }
      return -1;
    }

    /** Visits the raw entry names of a zip archive, see {@link #forEachEntry}. */
    @FunctionalInterface
    public interface EntryNameConsumer {
      /**
       * Visits the entry whose central directory header is at offset {@code cdindex}, and whose
       * UTF-8 encoded name is {@code buf[offset, offset + length)}.
       */
      void accept(int cdindex, byte[] buf, int offset, int length);
    }

    /**
     * Visits the raw names of every entry in the archive, in order, without decoding them. The
     * buffer passed to the consumer is the same for every entry, and may be the archive's backing
     * array, so it must not be modified or retained after {@code accept} returns. Use {@link
     * #entry} to get the {@link Entry} for an offset.
     */
    public void forEachEntry(EntryNameConsumer consumer) {
      int limit = cd.limit();
      byte[] buf;
      int base;
      if (cd.hasArray()) {
        buf = cd.array();
        base = cd.arrayOffset();
      } else {
        buf = new byte[limit];
        cd.get(0, buf);
        base = 0;
      }
      for (int cdindex = 0; cdindex < limit; ) {
        checkSignature(path, cd, cdindex, 1, 2, "CENSIG");
        int nameLength = cd.getChar(cdindex + CENNAM);
        int extLength = cd.getChar(cdindex + CENEXT);
        int commentLength = cd.getChar(cdindex + CENCOM);
        int nameOffset = cdindex + CENHDR;
        Objects.checkFromIndexSize(nameOffset, nameLength, limit);
        consumer.accept(cdindex, buf, base + nameOffset, nameLength);
        cdindex = nameOffset + nameLength + extLength + commentLength;
      }
    }

    /** Returns the entry whose central directory header is at offset {@code cdindex}. */
    public Entry entry(int cdindex) {
      return new Entry(path, chan, cd, cdindex);
    }

    @Override
    public Iterator<Entry> iterator() {
      return new ZipIterator(path, chan, cd);
    }

    @Override
    public void close() throws IOException {
      chan.close();
    }
  }

  /** An entry in a zip archive. */
  public static class Entry implements Supplier<byte[]> {

    private final Path path;
    private final FileChannel chan;
    private final ByteBuffer cd;
    private final int cdindex;

    public Entry(Path path, FileChannel chan, ByteBuffer cd, int cdindex) {
      this.path = path;
      this.chan = chan;
      this.cd = cd;
      this.cdindex = cdindex;
    }

    /**
     * The entry name. This is decoded on each call rather than stored, since most entries' names
     * are only read once.
     */
    public String name() {
      return ZipIterator.string(cd, cdindex + CENHDR, cd.getChar(cdindex + CENNAM));
    }

    /** The entry data. */
    public byte[] data() {
      // Read the offset and variable lengths from the central directory and then try to map in the
      // data section in one shot.
      long offset = UnsignedInts.toLong(cd.getInt(cdindex + CENOFF));
      if (offset == ZIP64_MAGICVAL) {
        // TODO(cushon): read the offset from the 'Zip64 Extended Information Extra Field'
        throw new AssertionError(
            String.format(
                "%s: %s requires missing zip64 support, please file a bug", path, name()));
      }
      int nameLength = cd.getChar(cdindex + CENNAM);
      int extLength = cd.getChar(cdindex + CENEXT);
      int compression = cd.getChar(cdindex + CENHOW);
      return switch (compression) {
        case 0x8 ->
            getBytes(
                offset,
                nameLength,
                extLength,
                UnsignedInts.toLong(cd.getInt(cdindex + CENSIZ)),
                /* deflate= */ true);
        case 0x0 ->
            getBytes(
                offset,
                nameLength,
                extLength,
                UnsignedInts.toLong(cd.getInt(cdindex + CENLEN)),
                /* deflate= */ false);
        default ->
            throw new AssertionError(
                String.format("unsupported compression mode: 0x%x", compression));
      };
    }

    /**
     * Number of extra bytes to read for each file, to avoid re-mapping the data if the local header
     * reports more extra field data than the central directory.
     */
    static final int EXTRA_FIELD_SLACK = 128;

    private byte[] getBytes(
        long offset, int nameLength, int cenExtLength, long size, boolean deflate) {
      if (size > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("unsupported zip entry size: " + size);
      }
      try {
        long mapLen =
            Math.min(
                LOCHDR + nameLength + cenExtLength + size + EXTRA_FIELD_SLACK,
                chan.size() - offset);
        ByteBuffer fc = mapOrRead(chan, offset, mapLen);
        checkSignature(path, fc, /* index= */ 0, 3, 4, "LOCSIG");
        int locExtLength = fc.getChar(LOCEXT);
        if (locExtLength > cenExtLength + EXTRA_FIELD_SLACK) {
          // If the local header's extra fields don't match the central directory and we didn't
          // leave enough slack, re-map the data section with the correct extra field length.
          fc = mapOrRead(chan, offset + LOCHDR + nameLength + locExtLength, size);
        } else {
          // Otherwise seek past the local header, name, and extra fields to the data.
          fc.position(LOCHDR + nameLength + locExtLength);
          fc.limit((int) (LOCHDR + nameLength + locExtLength + size));
        }
        byte[] bytes = new byte[(int) size];
        fc.get(bytes);
        if (deflate) {
          Inflater inf = new Inflater(/* nowrap= */ true);
          bytes = new InflaterInputStream(new ByteArrayInputStream(bytes), inf).readAllBytes();
          inf.end();
        }
        return bytes;
      } catch (IOException e) {
        throw new IOError(e);
      }
    }

    @Override
    public byte[] get() {
      return data();
    }

    @Override
    public boolean equals(@Nullable Object obj) {
      return obj instanceof Entry that && cdindex == that.cdindex && path.equals(that.path);
    }

    @Override
    public int hashCode() {
      return Objects.hash(path, cdindex);
    }
  }

  static void checkSignature(Path path, ByteBuffer buf, int index, int i, int j, String name) {
    if (!isSignature(buf, index, i, j)) {
      throw new AssertionError(
          String.format(
              "%s: bad %s (expected: 0x%02x%02x%02x%02x, actual: 0x%08x)",
              path, name, i, j, (int) 'K', (int) 'P', buf.getInt(index)));
    }
  }

  static boolean isSignature(ByteBuffer buf, int index, int i, int j) {
    return (buf.get(index) == 'P')
        && (buf.get(index + 1) == 'K')
        && (buf.get(index + 2) == i)
        && (buf.get(index + 3) == j);
  }

  private Zip() {}
}
