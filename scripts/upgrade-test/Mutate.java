// Damages a database on purpose, to show that upgrade_test.py notices (--mutate). Run by the test, never by hand on a
// database of value: java -cp "<distribution>/lib/*" Mutate.java <rocksdb dir> put <family> <key> <value>
//                                                                              empty <family> | flip <family>
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.DBOptions;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteOptions;

public class Mutate {
  public static void main(String[] args) throws Exception {
    RocksDB.loadLibrary();
    String path = args[0];
    List<ColumnFamilyDescriptor> families = new ArrayList<>();
    try (Options options = new Options()) {
      for (byte[] name : RocksDB.listColumnFamilies(options, path)) families.add(new ColumnFamilyDescriptor(name));
    }
    List<ColumnFamilyHandle> handles = new ArrayList<>();
    try (DBOptions options = new DBOptions();
        RocksDB db = RocksDB.open(options, path, families, handles);
        WriteOptions synced = new WriteOptions().setSync(true)) {
      ColumnFamilyHandle family = null;
      for (int i = 0; i < families.size(); i++)
        if (new String(families.get(i).getName(), StandardCharsets.UTF_8).equals(args[2])) family = handles.get(i);
      if (family == null) throw new IllegalStateException("no column family " + args[2]);
      int rows = 0;
      switch (args[1]) {
        case "put" -> {
          db.put(family, synced, args[3].getBytes(StandardCharsets.UTF_8), args[4].getBytes(StandardCharsets.UTF_8));
          rows = 1;
        }
        case "empty" -> {
          try (RocksIterator it = db.newIterator(family)) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
              db.delete(family, synced, it.key());
              rows++;
            }
          }
        }
        // the last byte of the longest value
        case "flip" -> {
          byte[] key = null;
          byte[] value = new byte[0];
          try (RocksIterator it = db.newIterator(family)) {
            for (it.seekToFirst(); it.isValid(); it.next())
              if (it.value().length > value.length) {
                key = it.key();
                value = it.value();
              }
          }
          value[value.length - 1] ^= 1;
          db.put(family, synced, key, value);
          rows = 1;
        }
        default -> throw new IllegalArgumentException(args[1]);
      }
      if (rows == 0) throw new IllegalStateException("nothing to change in " + args[2]);
      System.out.println(args[1] + " " + args[2] + ": " + rows + " row(s)");
      handles.forEach(ColumnFamilyHandle::close);
    }
  }
}
