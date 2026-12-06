package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class RunFolderTest {

	private static Path initValidRunDir(Path root, String name) throws IOException {
		Path dir = root.resolve(name);
		Files.createDirectories(dir);
		Files.writeString(dir.resolve("run_facts.start.json"), "{\"clean\":true}\n", StandardCharsets.UTF_8);
		return dir;
	}

	@Test
	public void refuses_unset_setting() {
		Properties empty = new Properties();
		IllegalStateException ex1 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(empty));
		assertTrue(ex1.getMessage().contains("v33.run.dir"));

		Properties blank = new Properties();
		blank.setProperty("v33.run.dir", "   ");
		IllegalStateException ex2 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(blank));
		assertTrue(ex2.getMessage().contains("v33.run.dir"));
	}

	@Test
	public void refuses_a_folder_inside_the_census_root(@TempDir Path tmp) throws IOException {
		Path statRoot = tmp.resolve("census_root");
		Path insideStat = initValidRunDir(statRoot, "person/subrun");

		Properties prop1 = new Properties();
		prop1.setProperty("legacy.stat.root", statRoot.toString());
		prop1.setProperty("v33.run.dir", insideStat.toString());
		IllegalStateException ex1 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(prop1));
		assertTrue(ex1.getMessage().contains("v33.run.dir"));

		// Even when the target folder does not exist yet, data/census/person is refused upfront.
		Path censusPerson = tmp.resolve("data/census/person/run1");
		Properties prop2 = new Properties();
		prop2.setProperty("v33.run.dir", censusPerson.toString());
		IllegalStateException ex2 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(prop2));
		assertTrue(ex2.getMessage().contains("v33.run.dir"));
	}

	@Test
	public void refuses_a_folder_without_a_start_file(@TempDir Path tmp) throws IOException {
		Path noStart = tmp.resolve("run_no_start");
		Files.createDirectories(noStart);

		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", noStart.toString());
		IllegalStateException ex = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(prop));
		assertTrue(ex.getMessage().contains("run_facts.start.json"));
	}

	@Test
	public void claim_refuses_a_second_start(@TempDir Path tmp) throws IOException {
		Path dir = initValidRunDir(tmp, "run_ok");
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", dir.toString());

		RunFolder rf = RunFolder.open(prop);
		rf.claim("population");
		assertTrue(Files.isRegularFile(dir.resolve(".population.started")));

		assertThrows(IllegalStateException.class, () -> rf.claim("population"));
	}

	@Test
	public void population_file_uses_two_digit_prefecture(@TempDir Path tmp) throws IOException {
		Path dir = initValidRunDir(tmp, "run_paths");
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", dir.toString());

		RunFolder rf = RunFolder.open(prop);
		assertEquals(
				dir.toAbsolutePath().normalize().resolve("population/13/population_13101.csv"),
				rf.populationFile("13101"));
		assertEquals(
				dir.toAbsolutePath().normalize().resolve("population/01/population_01101.csv"),
				rf.populationFile("01101"));
	}
}
