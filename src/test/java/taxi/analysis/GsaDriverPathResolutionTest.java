package taxi.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.PathResolver;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GsaDriverPathResolutionTest {

    @Test
    void morrisAndSobolDriversResolveTokyoOutputViaPathResolver(@TempDir Path tempDir) {
        Path expected = Paths.get(PathResolver.getPflowHome(), "output", "trips", "taxi", "tokyo");
        assertEquals(expected, MorrisDriver.resolveTokyoTripsDir());
        assertEquals(expected, SobolDriver.resolveTokyoTripsDir());

        Path customHome = tempDir.resolve("custom_pflow_root");
        Path expectedCustom = customHome.resolve(Paths.get("output", "trips", "taxi", "tokyo"));
        assertEquals(expectedCustom, MorrisDriver.resolveTokyoTripsDir(customHome.toString()));
        assertEquals(expectedCustom, SobolDriver.resolveTokyoTripsDir(customHome.toString()));

        String osName = System.getProperty("os.name", "").toLowerCase();
        if (!osName.contains("win") && System.getenv("PFLOW_HOME") == null) {
            assertFalse(
                MorrisDriver.resolveTokyoTripsDir().toString().startsWith("H:"),
                "Non-Windows hosts must not fall back to a literal H: drive prefix"
            );
        }
    }

    @Test
    void morrisAndSobolAggregateFromResolvedTokyoTripsBase(@TempDir Path tempDir) throws Exception {
        Path paramsCsv = tempDir.resolve("gsa_params.csv");
        Files.writeString(
            paramsCsv,
            "name,min,max,default,unit\n"
                + "taxi.speed.kmh,15.0,25.0,20.0,km/h\n"
        );

        Path morrisStaging = tempDir.resolve("morris_staging");
        Files.createDirectories(morrisStaging);
        Files.writeString(
            morrisStaging.resolve("manifest.csv"),
            "sample_id,trajectory,step,perturbed_param,perturbed_value,config_path,output_dir\n"
                + "0,0,0,BASE,,cfg0.properties,sample_0000\n"
                + "1,0,1,taxi.speed.kmh,20.0,cfg1.properties,sample_0001\n"
        );

        Path tokyoBase = MorrisDriver.resolveTokyoTripsDir(tempDir.toString());
        Path run0 = tokyoBase.resolve("gsa_sample_0000").resolve("run_20261130_000000");
        Path run1 = tokyoBase.resolve("gsa_sample_0001").resolve("run_20261130_000001");
        Files.createDirectories(run0);
        Files.createDirectories(run1);
        Files.writeString(
            run0.resolve("validation.csv"),
            "category,metric,actual,target,tol,error_pct,passed\nTRIPS,m1,20,25,10,20.0,false\n"
        );
        Files.writeString(
            run1.resolve("validation.csv"),
            "category,metric,actual,target,tol,error_pct,passed\nTRIPS,m1,24,25,10,4.0,true\n"
        );

        Path morrisOut = tempDir.resolve("morris_results.csv");
        MorrisDriver.cmdAggregate(paramsCsv, morrisStaging, morrisOut, tokyoBase);
        List<String> morrisLines = Files.readAllLines(morrisOut);
        assertEquals(2, morrisLines.size());
        assertTrue(morrisLines.get(1).startsWith("taxi.speed.kmh,"), "Expected param row in morris_results.csv");
        assertFalse(morrisLines.get(1).endsWith(",0"), "Expected non-zero n_effects from resolved validation.csv");

        Path sobolStaging = tempDir.resolve("sobol_staging");
        Files.createDirectories(sobolStaging);
        Files.writeString(
            sobolStaging.resolve("manifest.csv"),
            "sample_id,matrix,row,replaced_col,output_dir\n"
                + "0,A,0,-1,sobol_sample_00000\n"
                + "1,A,1,-1,sobol_sample_00001\n"
                + "2,B,0,-1,sobol_sample_00002\n"
                + "3,B,1,-1,sobol_sample_00003\n"
                + "4,AB_0,0,0,sobol_sample_00004\n"
                + "5,AB_0,1,0,sobol_sample_00005\n"
        );
        double[] vals = {20.0, 30.0, 22.0, 28.0, 21.0, 29.0};
        for (int i = 0; i < vals.length; i++) {
            Path sRun = tokyoBase
                .resolve(String.format("sobol_sample_%05d", i))
                .resolve("run_20261130_010000");
            Files.createDirectories(sRun);
            Files.writeString(
                sRun.resolve("dashboard.csv"),
                "category,metric,value\n"
                    + "TRIPS,passenger_per_taxi," + vals[i] + "\n"
                    + "DISTANCE,avg_per_taxi_km," + (vals[i] * 5.0) + "\n"
                    + "DISTANCE,empty_running_pct,50.0\n"
                    + "FLEET,operating_rate_pct,68.6\n"
                    + "REVENUE,per_taxi_yen," + (vals[i] * 2000.0) + "\n"
            );
        }

        Path sobolOut = tempDir.resolve("sobol_results.csv");
        SobolDriver.cmdAggregate(morrisOut, paramsCsv, sobolStaging, sobolOut, tokyoBase);
        List<String> sobolLines = Files.readAllLines(sobolOut);
        assertTrue(sobolLines.size() >= 2, "Expected non-empty Sobol indices output");
    }
}
