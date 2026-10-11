import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;

/** Prints the base version of each stored chunk diff given in hex, one per line (run with the engine jar). */
public class ChunkDiffBases {
    public static void main(String[] args) throws Exception {
        for (String hex : args) {
            byte[] data = new byte[hex.length() / 2];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            }
            System.out.println(DiffCodec.deserialize(data).baseVersion());
        }
    }
}
