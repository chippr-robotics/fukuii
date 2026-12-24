import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.zip.CRC32C;

/**
 * Spec 018, B-1145: the golden vectors of version 2 of the changeset records (data-model.md section 4.3), built from
 * literal bytes. Shares no code with the codec. Run with {@code java ChangesetVectorsV2.java <outdir>} (JDK 25).
 */
public class ChangesetVectorsV2 {
  static byte[] rep(int b, int n) { byte[] a = new byte[n]; java.util.Arrays.fill(a, (byte) b); return a; }
  static byte[] hex(String s) { return HexFormat.of().parseHex(s.replace(" ", "")); }
  static byte[] join(byte[]... parts) throws Exception {
    var o = new ByteArrayOutputStream(); for (byte[] p : parts) o.write(p); return o.toByteArray();
  }
  static byte[] be(long value, int bytes) {
    byte[] a = new byte[bytes]; for (int i = 0; i < bytes; i++) a[i] = (byte) (value >>> (8 * (bytes - 1 - i))); return a;
  }
  static byte[] crc(byte[] of) { var c = new CRC32C(); c.update(of); return be(c.getValue(), 4); }

  static byte[] record(int kind, int flags, long number, int hash, int parent, int pre, int post, byte[] body) throws Exception {
    byte[] payload = join(new byte[] {0x02, (byte) kind, (byte) flags}, be(number, 8), rep(hash, 32), rep(parent, 32),
        rep(pre, 32), rep(post, 32), body);
    return join(payload, crc(payload));
  }

  public static void main(String[] args) throws Exception {
    byte[] check = crc("123456789".getBytes(StandardCharsets.US_ASCII));
    if (!HexFormat.of().formatHex(check).equals("e3069283")) throw new IllegalStateException("not CRC32C");

    byte[] node = hex("c2 01 02");                                             // block 1: the account trie's new root
    byte[] extension = join(hex("e4 82 00 ab a0"), rep(0xbb, 32));             // block 2: a deleted storage-trie node
    byte[] replaced = join(hex("f8 20"), rep(0xcc, 32));                       // block 4: replaces that node
    byte[] storageKey = join(hex("02 21"), rep(0xaa, 32), hex("1a"));          // tag, key length 33, owner ++ HP([a])

    String[] names = {"undo-1", "undo-2", "undo-3", "undo-4", "redo-1", "redo-2", "redo-4"};
    byte[][] vectors = {
      // one entry: the account root, shape 04 (no prior, a next), the CRC of the next
      record(1, 0, 1, 0x11, 0x22, 0x33, 0x44, join(hex("01 01 01 00 04"), crc(node))),
      // one entry: shape 01 (a prior in full, no next)
      record(1, 0, 2, 0x55, 0x11, 0x44, 0x66, join(hex("01"), storageKey, hex("01 25"), extension)),
      // a tombstone
      record(1, 2, 3, 0x77, 0x55, 0x66, 0x88, hex("00")),
      // one entry: shape 05 (a prior in full, a next)
      record(1, 0, 4, 0x99, 0x77, 0x88, 0xaa, join(hex("01"), storageKey, hex("05 25"), extension, crc(replaced))),
      // the redo of blocks 1, 2 and 4: a next, no next, a next
      record(3, 0, 1, 0x11, 0x22, 0x33, 0x44, join(hex("01 01 01 00 01 03"), node)),
      record(3, 0, 2, 0x55, 0x11, 0x44, 0x66, join(hex("01"), storageKey, hex("00"))),
      record(3, 0, 4, 0x99, 0x77, 0x88, 0xaa, join(hex("01"), storageKey, hex("01 22"), replaced)),
    };
    Path out = Path.of(args.length > 0 ? args[0] : ".");
    for (int i = 0; i < vectors.length; i++) {
      String h = HexFormat.of().formatHex(vectors[i]);
      System.out.printf("%s: %d bytes, crc %s%n", names[i], vectors[i].length, h.substring(h.length() - 8));
      Files.writeString(out.resolve("changeset-v2-" + names[i] + ".hex"), h + "\n");
    }
  }
}
