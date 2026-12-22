package io.gameharness.player;

import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.List;

/** Aggregate supervised quantile model. Inputs are amplitude and main
 * axis. No example turns or per-session identifiers are stored. */
record GazeProfile(int version, List<Band> bands) {
    record Band(boolean vertical, int maximum, int examples, double[] seconds,
                double[] progress, double[] bend) {
        double value(double[] series, double t) {
            double u=Math.clamp(t,0,1)*(series.length-1);
            int i=Math.min((int)u,series.length-2);
            return series[i]+(series[i+1]-series[i])*(u-i);
        }
        boolean valid() {
            if (examples<16 || seconds==null || seconds.length!=3 || progress==null || bend==null
                    || progress.length!=13 || bend.length!=13 || progress[0]!=0 || progress[12]!=1
                    || bend[0]!=0 || bend[12]!=0) return false;
            double prior=0;
            for(double d:seconds) {
                if(!Double.isFinite(d)||d<.04||d>1.2||d<prior)return false;
                prior=d;
            }
            prior=0;
            for(double d:progress) {
                if(!Double.isFinite(d)||d<prior||d>1)return false;
                prior=d;
            }
            for(double d:bend)if(!Double.isFinite(d)||Math.abs(d)>.15)return false;
            return true;
        }
    }

    GazeProfile {
        bands=List.copyOf(bands);
        if(version!=1 || bands.size()!=18)throw new IllegalArgumentException("Invalid motion profile");
        int[] limits={5,10,20,35,55,80,110,150,195};
        for(int i=0;i<bands.size();i++) {
            var b=bands.get(i);
            if(!b.valid() || b.maximum!=limits[i%9] || b.vertical!=(i>=9))
                throw new IllegalArgumentException("Invalid motion samples");
        }
    }

    Band predict(double yaw, double pitch) {
        int base=Math.abs(pitch)>Math.abs(yaw)?9:0;
        double d=Math.hypot(yaw,pitch);
        for(int i=base;i<base+8;i++)if(d<=bands.get(i).maximum)return bands.get(i);
        return bands.get(base+8);
    }

    static GazeProfile load(Path file) throws IOException {
        if(!Files.exists(file))return null;
        if(!Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS)||Files.size(file)>32768)
            throw new IOException("Invalid gaze profile");
        return new Gson().fromJson(Files.readString(file),GazeProfile.class);
    }
}
