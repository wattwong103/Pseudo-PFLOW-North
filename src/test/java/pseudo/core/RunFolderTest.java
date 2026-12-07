package pseudo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

		// Case-variant protected path is also refused upfront.
		Properties propCase = new Properties();
		propCase.setProperty("v33.run.dir", tmp.resolve("Data/Census/Person/run1").toString());
		IllegalStateException exCase = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(propCase));
		assertTrue(exCase.getMessage().contains("v33.run.dir"));
		assertFalse(exCase.getMessage().contains("not an existing directory"));
	}

	@Test
	public void refuses_symlinked_ancestor_or_enclosing_census_root(@TempDir Path tmp) throws IOException {
		Path statRoot = tmp.resolve("real_census");
		Files.createDirectories(statRoot);
		Path symStat = tmp.resolve("sym_census");
		Files.createSymbolicLink(symStat, statRoot);

		// Leaf does not exist yet, traversed through symlink into legacy.stat.root.
		Properties propSymStat = new Properties();
		propSymStat.setProperty("legacy.stat.root", statRoot.toString());
		propSymStat.setProperty("v33.run.dir", symStat.resolve("nonexistent_run").toString());
		IllegalStateException ex1 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(propSymStat));
		assertTrue(ex1.getMessage().contains("legacy.stat.root"));

		// Leaf does not exist yet, traversed through symlink into data/census/person.
		Path realProtected = tmp.resolve("workspace/data/census/person");
		Files.createDirectories(realProtected);
		Path symProtected = tmp.resolve("shortcut_person");
		Files.createSymbolicLink(symProtected, realProtected);
		Properties propSymProtected = new Properties();
		propSymProtected.setProperty("v33.run.dir", symProtected.resolve("new_run").toString());
		IllegalStateException ex2 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(propSymProtected));
		assertTrue(ex2.getMessage().contains("data/census/person"));

		// v33.census.root is also guarded, as is a run folder enclosing the census root.
		Path enclosing = initValidRunDir(tmp, "enclosing");
		Properties propV33Census = new Properties();
		propV33Census.setProperty("v33.census.root", enclosing.resolve("sub_census").toString());
		propV33Census.setProperty("v33.run.dir", enclosing.toString());
		IllegalStateException ex3 = assertThrows(IllegalStateException.class,
				() -> RunFolder.open(propV33Census));
		assertTrue(ex3.getMessage().contains("v33.census.root"));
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

		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> rf.claim("population"));
		assertTrue(ex.getMessage().contains("new run folder"),
				"Expected second-start error to say a new run folder is needed, got: " + ex.getMessage());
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

	@Test
	public void table_and_person_facts_paths_and_sorted_population_listing(@TempDir Path tmp) throws IOException {
		Path dir = initValidRunDir(tmp, "run_tables_paths");
		Properties prop = new Properties();
		prop.setProperty("v33.run.dir", dir.toString());

		RunFolder rf = RunFolder.open(prop);
		Path base = dir.toAbsolutePath().normalize();
		assertEquals(base.resolve("tables/households/13/households_13101.csv"), rf.householdsFile("13101"));
		assertEquals(base.resolve("tables/persons/01/persons_01101.csv"), rf.personsFile("01101"));
		assertEquals(base.resolve("facts/person_facts.json"), rf.personFactsFile());
		assertTrue(rf.listPopulationFiles().isEmpty());

		Path p13102 = rf.populationFile("13102");
		Path p01101 = rf.populationFile("01101");
		Path p13101 = rf.populationFile("13101");
		Files.createDirectories(p13102.getParent());
		Files.createDirectories(p01101.getParent());
		Files.writeString(p13102, "h\n", StandardCharsets.UTF_8);
		Files.writeString(p01101, "h\n", StandardCharsets.UTF_8);
		Files.writeString(p13101, "h\n", StandardCharsets.UTF_8);

		assertEquals(
				java.util.Arrays.asList(p01101, p13101, p13102),
				rf.listPopulationFiles());
	}
}
