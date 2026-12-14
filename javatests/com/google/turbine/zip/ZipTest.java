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

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.hash.Hashing;
import com.google.turbine.testing.TestFds;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/// [Zip]Test
@RunWith(JUnit4.class)
public class ZipTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  @Test
  public void testEntries() throws IOException {
    testEntries(1000);
  }

  @Test
  public void zip64_testEntries() throws IOException {
    testEntries(70000);
  }

  @Test
  public void compression() throws IOException {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(path))) {
      for (int i = 0; i < 2; i++) {
        String name = "entry" + i;
        byte[] bytes = name.getBytes(UTF_8);
        jos.putNextEntry(new JarEntry(name));
        jos.write(bytes);
      }
    }
    assertThat(actual(path)).isEqualTo(expected(path));
  }

  private void testEntries(int entries) throws IOException {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(path))) {
      for (int i = 0; i < entries; i++) {
        String name = "entry" + i;
        byte[] bytes = name.getBytes(UTF_8);
        createEntry(jos, name, bytes);
      }
    }
    assertThat(actual(path)).isEqualTo(expected(path));
  }

  private static void createEntry(ZipOutputStream jos, String name, byte[] bytes)
      throws IOException {
    JarEntry je = new JarEntry(name);
    je.setMethod(JarEntry.STORED);
    je.setSize(bytes.length);
    je.setCrc(Hashing.crc32().hashBytes(bytes).padToLong());
    jos.putNextEntry(je);
    jos.write(bytes);
  }

  private static Map<String, Long> actual(Path path) throws IOException {
    Map<String, Long> result = new LinkedHashMap<>();
    for (Zip.Entry e : new Zip.ZipIterable(path)) {
      result.put(e.name(), Hashing.goodFastHash(128).hashBytes(e.data()).padToLong());
    }
    return result;
  }

  private static Map<String, Long> expected(Path path) throws IOException {
    Map<String, Long> result = new LinkedHashMap<>();
    try (JarFile jf = new JarFile(path.toFile())) {
      Enumeration<JarEntry> entries = jf.entries();
      while (entries.hasMoreElements()) {
        JarEntry je = entries.nextElement();
        result.put(
            je.getName(),
            Hashing.goodFastHash(128).hashBytes(jf.getInputStream(je).readAllBytes()).padToLong());
      }
    }
    return result;
  }

  @Test
  public void attributes() throws Exception {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    Files.delete(path);
    try (FileSystem fs =
        FileSystems.newFileSystem(
            URI.create("jar:" + path.toUri()), ImmutableMap.of("create", "true"))) {
      for (int i = 0; i < 3; i++) {
        String name = "entry" + i;
        byte[] bytes = name.getBytes(UTF_8);
        Path entry = fs.getPath(name);
        Files.write(entry, bytes);
        Files.setLastModifiedTime(entry, FileTime.fromMillis(0));
      }
    }
    assertThat(actual(path)).isEqualTo(expected(path));
  }

  @Test
  public void zipFileCommentsAreSupported() throws Exception {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    Files.delete(path);
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
      zos.setComment("this is a comment");
    }
    assertThat(actual(path)).isEqualTo(expected(path));
  }

  @Test
  public void malformedComment() throws Exception {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    Files.delete(path);

    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
      zos.setComment("this is a comment");
    }
    Files.writeString(path, "trailing garbage", StandardOpenOption.APPEND);

    ZipException e = assertThrows(ZipException.class, () -> actual(path));
    assertThat(e).hasMessageThat().isEqualTo("zip file comment length was 33, expected 17");
  }

  // Create a zip64 archive with an extensible data sector
  @Test
  public void zip64extension() throws IOException {

    ByteBuffer buf = ByteBuffer.allocate(1000);
    buf.order(ByteOrder.LITTLE_ENDIAN);

    // The jar has a single entry named 'hello', with the value 'world'
    byte[] name = "hello".getBytes(UTF_8);
    byte[] value = "world".getBytes(UTF_8);
    int crc = Hashing.crc32().hashBytes(value).asInt();

    int localHeaderPosition = buf.position();

    // local file header signature     4 bytes  (0x04034b50)
    buf.putInt((int) ZipFile.LOCSIG);
    // version needed to extract       2 bytes
    buf.putShort((short) 0);
    // general purpose bit flag        2 bytes
    buf.putShort((short) 0);
    // compression method              2 bytes
    buf.putShort((short) 0);
    // last mod file time              2 bytes
    buf.putShort((short) 0);
    // last mod file date              2 bytes
    buf.putShort((short) 0);
    // crc-32                          4 bytes
    buf.putInt(crc);
    // compressed size                 4 bytes
    buf.putInt(value.length);
    // uncompressed size               4 bytes
    buf.putInt(value.length);
    // file name length                2 bytes
    buf.putShort((short) name.length);
    // extra field length              2 bytes
    buf.putShort((short) 0);
    // file name (variable size)
    buf.put(name);
    // extra field (variable size)
    // file data
    buf.put(value);

    int centralDirectoryPosition = buf.position();

    // central file header signature   4 bytes  (0x02014b50)
    buf.putInt((int) ZipFile.CENSIG);
    // version made by                 2 bytes
    buf.putShort((short) 0);
    // version needed to extract       2 bytes
    buf.putShort((short) 0);
    // general purpose bit flag        2 bytes
    buf.putShort((short) 0);
    // compression method              2 bytes
    buf.putShort((short) 0);
    // last mod file time              2 bytes
    buf.putShort((short) 0);
    // last mod file date              2 bytes
    buf.putShort((short) 0);
    // crc-32                          4 bytes
    buf.putInt(crc);
    // compressed size                 4 bytes
    buf.putInt(value.length);
    // uncompressed size               4 bytes
    buf.putInt(value.length);
    // file name length                2 bytes
    buf.putShort((short) name.length);
    // extra field length              2 bytes
    buf.putShort((short) 0);
    // file comment length             2 bytes
    buf.putShort((short) 0);
    // disk number start               2 bytes
    buf.putShort((short) 0);
    // internal file attributes        2 bytes
    buf.putShort((short) 0);
    // external file attributes        4 bytes
    buf.putInt(0);
    // relative offset of local header 4 bytes
    buf.putInt(localHeaderPosition);
    // file name (variable size)
    buf.put(name);

    int centralDirectorySize = buf.position() - centralDirectoryPosition;
    int zip64eocdPosition = buf.position();

    // zip64 end of central dir
    // signature                       4 bytes  (0x06064b50)
    buf.putInt(Zip.ZIP64_ENDSIG);
    // size of zip64 end of central
    // directory record                8 bytes
    buf.putLong(Zip.ZIP64_ENDSIZ + 5);
    // version made by                 2 bytes
    buf.putShort((short) 0);
    // version needed to extract       2 bytes
    buf.putShort((short) 0);
    // number of this disk             4 bytes
    buf.putInt(0);
    // number of the disk with the
    // start of the central directory  4 bytes
    buf.putInt(0);
    // total number of entries in the
    // central directory on this disk  8 bytes
    buf.putLong(1);
    // total number of entries in the
    // central directory               8 bytes
    buf.putLong(1);
    // size of the central directory   8 bytes
    buf.putLong(centralDirectorySize);
    // offset of start of central
    // directory with respect to
    // offset of start of central
    // the starting disk number        8 bytes
    buf.putLong(centralDirectoryPosition);
    // zip64 extensible data sector    (variable size)
    buf.put((byte) 3);
    buf.putInt(42);

    // zip64 end of central dir locator
    // signature                       4 bytes  (0x07064b50)
    buf.putInt(Zip.ZIP64_LOCSIG);
    // number of the disk with the
    // start of the zip64 end of
    // central directory               4 bytes
    buf.putInt(0);
    // relative offset of the zip64
    // end of central directory record 8 bytes
    buf.putLong(zip64eocdPosition);
    // total number of disks           4 bytes
    buf.putInt(0);

    // end of central dir signature    4 bytes  (0x06054b50)
    buf.putInt((int) ZipFile.ENDSIG);
    // number of this disk             2 bytes
    buf.putShort((short) 0);
    // number of the disk with the
    // start of the central directory  2 bytes
    buf.putShort((short) 0);
    // total number of entries in the
    // central directory on this disk  2 bytes
    buf.putShort((short) 1);
    // total number of entries in
    // the central directory           2 bytes
    buf.putShort((short) Zip.ZIP64_MAGICCOUNT);
    // size of the central directory   4 bytes
    buf.putInt(centralDirectorySize);
    // offset of start of central
    // directory with respect to
    // the starting disk number        4 bytes
    buf.putInt(centralDirectoryPosition);
    //         .ZIP file comment length        2 bytes
    buf.putShort((short) 0);
    //         .ZIP file comment       (variable size)

    byte[] bytes = new byte[buf.position()];
    buf.rewind();
    buf.get(bytes);
    Path path = temporaryFolder.newFile("test.jar").toPath();
    Files.write(path, bytes);
    assertThat(actual(path)).isEqualTo(expected(path));
    assertForEachEntryMatchesIterator(path);
  }

  private static void assertForEachEntryMatchesIterator(Path path) throws IOException {
    List<String> expectedNames = new ArrayList<>();
    Map<String, byte[]> expectedData = new LinkedHashMap<>();
    try (Zip.ZipIterable zip = new Zip.ZipIterable(path)) {
      for (Zip.Entry e : zip) {
        expectedNames.add(e.name());
        expectedData.put(e.name(), e.data());
      }
    }
    Zip.CentralDirectory cd;
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      cd = Zip.CentralDirectory.read(path, chan);
    }
    List<String> rawNames = new ArrayList<>();
    List<String> entryNames = new ArrayList<>();
    Map<String, byte[]> actualData = new LinkedHashMap<>();
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      cd.forEachEntry((cdindex, buf, offset, length) -> {
        String rawName = new String(buf, offset, length, UTF_8);
        rawNames.add(rawName);
        entryNames.add(cd.entryName(cdindex));
        try {
          actualData.put(rawName, cd.readEntry(chan, cdindex));
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      });
    }
    assertThat(rawNames).containsExactlyElementsIn(expectedNames).inOrder();
    assertThat(entryNames).containsExactlyElementsIn(expectedNames).inOrder();
    for (Map.Entry<String, byte[]> e : expectedData.entrySet()) {
      assertThat(actualData.get(e.getKey())).isEqualTo(e.getValue());
    }
  }

  private static void writeEntryWithMetadata(
      ZipOutputStream zos, String name, byte[] data, byte[] extra, String comment)
      throws IOException {
    ZipEntry entry = new ZipEntry(name);
    if (extra.length > 0) {
      entry.setExtra(extra);
    }
    if (!comment.isEmpty()) {
      entry.setComment(comment);
    }
    zos.putNextEntry(entry);
    zos.write(data);
    zos.closeEntry();
  }

  @Test
  public void forEachEntry_commentsExtraFieldsAndZipComment() throws IOException {
    Path path = temporaryFolder.newFile("metadata-heap.jar").toPath();
    // Custom extra field block: 2-byte header ID (0x5555), 2-byte data size (3), 3-byte payload.
    byte[] extra7 = new byte[] {0x55, 0x55, 3, 0, 1, 2, 3};
    byte[] extra10 = new byte[] {0x66, 0x66, 6, 0, 9, 8, 7, 6, 5, 4};
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      writeEntryWithMetadata(
          zos, "a/CommentOnly.class", "c1".getBytes(UTF_8), new byte[0], "entry comment one");
      writeEntryWithMetadata(zos, "a/ExtraOnly.class", "c2".getBytes(UTF_8), extra7, "");
      writeEntryWithMetadata(
          zos, "b/Both.class", "c3".getBytes(UTF_8), extra10, "both extra and comment");
      writeEntryWithMetadata(zos, "b/Plain.class", "c4".getBytes(UTF_8), new byte[0], "");
      writeEntryWithMetadata(
          zos, "p/\u00e9/NonAscii.class", "c5".getBytes(UTF_8), extra7, "non-ascii \u00fc");
      zos.setComment("zip-level comment");
    }
    // Keep the central directory well below MMAP_THRESHOLD (64 KiB) to exercise the heap branch.
    assertThat(Files.size(path)).isLessThan(64 * 1024L);
    assertForEachEntryMatchesIterator(path);
  }

  @Test
  public void forEachEntry_mappedCentralDirectory() throws IOException {
    Path path = temporaryFolder.newFile("metadata-mapped.jar").toPath();
    byte[] extra = new byte[] {0x55, 0x55, 4, 0, 1, 2, 3, 4};
    int entryCount = 1200;
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      for (int i = 0; i < entryCount; i++) {
        String name = String.format("pkg%02d/Class%04d.class", i % 20, i);
        byte[] data = ("payload-" + i).getBytes(UTF_8);
        String comment = i % 2 == 0 ? "comment-" + i : "";
        writeEntryWithMetadata(zos, name, data, i % 3 == 0 ? extra : new byte[0], comment);
      }
      zos.setComment("mapped archive comment");
    }
    // Each CEN header is >= 46 + 21 = 67 bytes, so 1200 entries exceed MMAP_THRESHOLD (64 KiB).
    assertThat(Files.size(path)).isGreaterThan(64 * 1024L);
    assertForEachEntryMatchesIterator(path);
  }

  @Test
  public void forEachEntry_truncatedNameThrows() throws IOException {
    Path path = temporaryFolder.newFile("truncated-name.jar").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
    }
    byte[] bytes = Files.readAllBytes(path);
    int cen = -1;
    for (int i = bytes.length - 4; i >= 0; i--) {
      if (bytes[i] == 'P' && bytes[i + 1] == 'K' && bytes[i + 2] == 1 && bytes[i + 3] == 2) {
        cen = i;
        break;
      }
    }
    assertThat(cen).isAtLeast(0);
    // Inflate CENNAM past the end of the central directory.
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putChar(cen + Zip.CENNAM, (char) 0x0400);
    Files.write(path, bytes);
    Zip.CentralDirectory cd;
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      cd = Zip.CentralDirectory.read(path, chan);
    }
    assertThrows(ZipException.class, () -> cd.forEachEntry((cdindex, buf, offset, length) -> {}));
  }

  @Test
  public void zip64Offset() throws Exception {
    Path path = temporaryFolder.newFile("test.jar").toPath();
    Files.delete(path);

    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      byte[] gb = new byte[1 << 30];
      for (int i = 1; i <= 5; i++) {
        createEntry(zos, "entry" + i, gb);
      }
    }

    List<String> names = new ArrayList<>();
    Iterator<Zip.Entry> it = new Zip.ZipIterable(path).iterator();
    Zip.Entry entry = null;
    while (it.hasNext()) {
      entry = it.next();
      names.add(entry.name());
    }
    Zip.Entry lastEntry = entry;

    assertThat(names).containsExactly("entry1", "entry2", "entry3", "entry4", "entry5").inOrder();
    AssertionError e = assertThrows(AssertionError.class, lastEntry::data);
    assertThat(e)
        .hasMessageThat()
        .contains("entry5 requires missing zip64 support, please file a bug");
  }

  @Test
  public void zipIterable_invalidFileClosesChannel() throws IOException {
    Path bad = temporaryFolder.newFile("invalid.jar").toPath();
    Files.writeString(bad, "not a zip");
    assertThrows(ZipException.class, () -> new Zip.ZipIterable(bad));
    TestFds.assertOpenFdsUnder(temporaryFolder.getRoot().toPath(), 0);
  }

  private static int findCenOffset(byte[] bytes) {
    for (int i = bytes.length - 4; i >= 0; i--) {
      if (bytes[i] == 'P' && bytes[i + 1] == 'K' && bytes[i + 2] == 1 && bytes[i + 3] == 2) {
        return i;
      }
    }
    throw new AssertionError("CENSIG not found");
  }

  @Test
  public void readEntry_badLocSigThrowsZipException() throws IOException {
    Path path = temporaryFolder.newFile("bad-locsig.jar").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
    }
    byte[] bytes = Files.readAllBytes(path);
    bytes[0] = 0;
    Files.write(path, bytes);

    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      ZipException e = assertThrows(ZipException.class, () -> cd.readEntry(chan, 0));
      assertThat(e).hasMessageThat().contains("bad LOCSIG");
    }
  }

  @Test
  public void readEntry_locExtLengthExceedsFileSizeWithinSlackThrowsZipException()
      throws IOException {
    Path path = temporaryFolder.newFile("bad-locext-slack.jar").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
    }
    byte[] bytes = Files.readAllBytes(path);
    // Larger than remaining file bytes, but <= cenExtLength (0) + EXTRA_FIELD_SLACK (128).
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putChar(Zip.LOCEXT, (char) 100);
    Files.write(path, bytes);

    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      ZipException e = assertThrows(ZipException.class, () -> cd.readEntry(chan, 0));
      assertThat(e).hasMessageThat().isEqualTo("unexpected EOF");
    }
  }

  @Test
  public void readEntry_locExtLengthExceedsFileSizeBeyondSlackThrowsZipException()
      throws IOException {
    for (int payloadSize : new int[] {5, 70_000}) {
      Path path = temporaryFolder.newFile("bad-locext-remap-" + payloadSize + ".jar").toPath();
      try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
        createEntry(zos, "hello", new byte[payloadSize]);
      }
      byte[] bytes = Files.readAllBytes(path);
      // Larger than cenExtLength (0) + EXTRA_FIELD_SLACK (128), forcing the re-map branch past EOF.
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putChar(Zip.LOCEXT, (char) 500);
      Files.write(path, bytes);

      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
        ZipException e = assertThrows(ZipException.class, () -> cd.readEntry(chan, 0));
        assertThat(e).hasMessageThat().isEqualTo("unexpected EOF");
      }
    }
  }

  @Test
  public void readEntry_truncatedLocalHeaderOffsetThrowsZipException() throws IOException {
    for (int delta : new int[] {-10, 10}) {
      Path path = temporaryFolder.newFile("bad-cenoff-" + delta + ".jar").toPath();
      try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
        createEntry(zos, "hello", "world".getBytes(UTF_8));
      }
      byte[] bytes = Files.readAllBytes(path);
      int cen = findCenOffset(bytes);
      ByteBuffer.wrap(bytes)
          .order(ByteOrder.LITTLE_ENDIAN)
          .putInt(cen + Zip.CENOFF, bytes.length + delta);
      Files.write(path, bytes);

      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
        ZipException e = assertThrows(ZipException.class, () -> cd.readEntry(chan, 0));
        assertThat(e).hasMessageThat().isEqualTo("unexpected EOF");
      }
    }
  }

  @Test
  public void readEntry_locExtLengthBeyondSlackValidArchive() throws IOException {
    byte[] name = "hello".getBytes(UTF_8);
    byte[] value = "world".getBytes(UTF_8);
    byte[] locExtra = new byte[200];
    int crc = Hashing.crc32().hashBytes(value).asInt();

    ByteBuffer buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt((int) ZipFile.LOCSIG);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putInt(crc);
    buf.putInt(value.length);
    buf.putInt(value.length);
    buf.putShort((short) name.length);
    buf.putShort((short) locExtra.length);
    buf.put(name);
    buf.put(locExtra);
    buf.put(value);

    int cenPos = buf.position();
    buf.putInt((int) ZipFile.CENSIG);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putInt(crc);
    buf.putInt(value.length);
    buf.putInt(value.length);
    buf.putShort((short) name.length);
    buf.putShort((short) 0); // cenExtLength = 0 while locExtLength = 200 (> EXTRA_FIELD_SLACK)
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putInt(0);
    buf.putInt(0);
    buf.put(name);

    int cenSize = buf.position() - cenPos;
    buf.putInt((int) ZipFile.ENDSIG);
    buf.putShort((short) 0);
    buf.putShort((short) 0);
    buf.putShort((short) 1);
    buf.putShort((short) 1);
    buf.putInt(cenSize);
    buf.putInt(cenPos);
    buf.putShort((short) 0);

    byte[] archive = new byte[buf.position()];
    buf.flip().get(archive);
    Path path = temporaryFolder.newFile("large-locext.jar").toPath();
    Files.write(path, archive);

    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      assertThat(cd.readEntry(chan, 0)).isEqualTo(value);
    }
  }

  @Test
  public void centralDirectoryRead_badEndSigThrowsZipException() throws IOException {
    Path path = temporaryFolder.newFile("bad-endsig.jar").toPath();
    Files.write(path, new byte[64]);
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      ZipException e =
          assertThrows(ZipException.class, () -> Zip.CentralDirectory.read(path, chan));
      assertThat(e).hasMessageThat().contains("bad ENDSIG");
    }
  }

  @Test
  public void centralDirectoryRead_negativeCdOffsetThrowsZipException() throws IOException {
    for (int cdSize : new int[] {500, 70_000}) {
      Path path = temporaryFolder.newFile("neg-cdoff-" + cdSize + ".jar").toPath();
      try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
        createEntry(zos, "hello", "world".getBytes(UTF_8));
      }
      byte[] bytes = Files.readAllBytes(path);
      int eocd = bytes.length - Zip.ENDHDR;
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(eocd + Zip.ENDSIZ, cdSize);
      Files.write(path, bytes);
      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        ZipException e =
            assertThrows(ZipException.class, () -> Zip.CentralDirectory.read(path, chan));
        assertThat(e).hasMessageThat().contains("invalid zip offset");
      }
    }
  }

  @Test
  public void centralDirectoryRead_tinyZip64SentinelThrowsZipException() throws IOException {
    ByteBuffer eocd = ByteBuffer.allocate(Zip.ENDHDR).order(ByteOrder.LITTLE_ENDIAN);
    eocd.putInt(Zip.ENDSIG);
    eocd.putChar(Zip.ENDTOT, (char) Zip.ZIP64_MAGICCOUNT);
    Path path = temporaryFolder.newFile("tiny-zip64.jar").toPath();
    Files.write(path, eocd.array());
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      ZipException e =
          assertThrows(ZipException.class, () -> Zip.CentralDirectory.read(path, chan));
      assertThat(e).hasMessageThat().contains("invalid zip offset");
    }
  }

  @Test
  public void centralDirectoryRead_unsupportedZip64CdSizeThrowsZipException() throws IOException {
    for (long badSize : new long[] {-2L, (long) Integer.MAX_VALUE + 1}) {
      ByteBuffer buf =
          ByteBuffer.allocate(Zip.ZIP64_ENDHDR + Zip.ZIP64_LOCHDR + Zip.ENDHDR)
              .order(ByteOrder.LITTLE_ENDIAN);
      buf.putInt(0, Zip.ZIP64_ENDSIG);
      buf.putLong(Zip.ZIP64_ENDSIZ, badSize);
      int loc = Zip.ZIP64_ENDHDR;
      buf.putInt(loc, Zip.ZIP64_LOCSIG);
      buf.putLong(loc + 8, 0L);
      int eocd = loc + Zip.ZIP64_LOCHDR;
      buf.putInt(eocd, Zip.ENDSIG);
      buf.putChar(eocd + Zip.ENDTOT, (char) Zip.ZIP64_MAGICCOUNT);
      Path path = temporaryFolder.newFile("bad-zip64-cdsize-" + badSize + ".jar").toPath();
      Files.write(path, buf.array());
      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        ZipException e =
            assertThrows(ZipException.class, () -> Zip.CentralDirectory.read(path, chan));
        assertThat(e).hasMessageThat().contains("unsupported zip read length");
      }
    }
  }

  @Test
  public void centralDirectoryRead_zip64LocatorOffsetOverflowIgnored() throws IOException {
    ByteBuffer buf =
        ByteBuffer.allocate(Zip.ZIP64_LOCHDR + Zip.ENDHDR).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, Zip.ZIP64_LOCSIG);
    buf.putLong(8, Long.MAX_VALUE);
    int eocd = Zip.ZIP64_LOCHDR;
    buf.putInt(eocd, Zip.ENDSIG);
    buf.putChar(eocd + Zip.ENDTOT, (char) Zip.ZIP64_MAGICCOUNT);
    buf.putInt(eocd + Zip.ENDSIZ, 0);
    Path path = temporaryFolder.newFile("zip64-loc-overflow.jar").toPath();
    Files.write(path, buf.array());
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      cd.forEachEntry((_, _, _, _) -> {});
    }
  }

  @Test
  public void forEachEntry_truncatedExtraAndCommentThrowZipException() throws IOException {
    for (int fieldOffset : new int[] {Zip.CENEXT, Zip.CENCOM}) {
      Path path = temporaryFolder.newFile("truncated-cen-" + fieldOffset + ".jar").toPath();
      try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
        createEntry(zos, "hello", "world".getBytes(UTF_8));
      }
      byte[] bytes = Files.readAllBytes(path);
      int cen = findCenOffset(bytes);
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putChar(cen + fieldOffset, (char) 64);
      Files.write(path, bytes);
      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
        ZipException e =
            assertThrows(ZipException.class, () -> cd.forEachEntry((_, _, _, _) -> {}));
        assertThat(e).hasMessageThat().contains("truncated CEN entry");
      }
    }
  }

  @Test
  public void forEachEntry_badCenHeaderThrowsZipException() throws IOException {
    Path path = temporaryFolder.newFile("bad-censig.jar").toPath();
    try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
      createEntry(zos, "hello", "world".getBytes(UTF_8));
    }
    byte[] bytes = Files.readAllBytes(path);
    int cen = findCenOffset(bytes);
    bytes[cen] = 0;
    Files.write(path, bytes);
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      ZipException e = assertThrows(ZipException.class, () -> cd.forEachEntry((_, _, _, _) -> {}));
      assertThat(e).hasMessageThat().contains("bad CEN header");
    }
  }

  @Test
  public void forEachEntry_shortCenHeaderThrowsZipException() throws IOException {
    Path path = temporaryFolder.newFile("short-cen.jar").toPath();
    byte[] bytes = new byte[10 + Zip.ENDHDR];
    ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(10, Zip.ENDSIG);
    buf.putInt(10 + Zip.ENDSIZ, 10);
    Files.write(path, bytes);
    try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
      Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
      ZipException e = assertThrows(ZipException.class, () -> cd.forEachEntry((_, _, _, _) -> {}));
      assertThat(e).hasMessageThat().contains("bad CEN header");
    }
  }
}
