package pseudo.acs;

import java.io.BufferedReader;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import jp.ac.ut.csis.pflow.geom2.LonLat;
import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;
import jp.ac.ut.csis.pflow.routing4.res.Network;
import jp.ac.ut.csis.pflow.routing4.res.Node;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.geotools.geometry.jts.JTS;
import org.geotools.geometry.jts.JTSFactoryFinder;
import org.geotools.referencing.CRS;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;

import org.opengis.referencing.FactoryException;
import org.opengis.referencing.crs.CoordinateReferenceSystem;
import org.opengis.referencing.operation.MathTransform;


import pseudo.res.City;
import pseudo.res.ECity;
import pseudo.res.ELabor;
import pseudo.res.EPTCity;
import pseudo.res.Facility;
import pseudo.res.Country;
import pseudo.res.GMesh;

public class DataAccessor {
	
	public static Network loadLocationData(String filename){
		Network res = new Network();
		try (BufferedReader br = new BufferedReader(new FileReader(filename))){
            String line;
            br.readLine();
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	String id = items[0];
            	double x = Double.parseDouble(items[1]);
            	double y = Double.parseDouble(items[2]);
                res.addNode(new Node(id, x, y));
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load location data: " + filename, e);
        }
		return res;
	}

	public static int loadPreSchoolData(String filename, Country japan){
		try (BufferedReader br = new BufferedReader(new FileReader(filename))){
            String line;
            br.readLine();
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	String gcode = items[0];
            	int id = Integer.parseInt(items[1]);
            	double x = Double.parseDouble(items[2]);
            	double y = Double.parseDouble(items[3]);
            	Facility school = new Facility(id, x, y, gcode, 300);
                City city = japan.getCity(gcode);
                if (city != null) {
                	city.addSchools(ELabor.PRE_SCHOOL, school);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load preschool data: " + filename, e);
        }
		return 1;
	}

	public static int loadSchoolData(String filename, Country japan){
		try (BufferedReader br = new BufferedReader(new FileReader(filename))){
            String line;
            br.readLine();
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	int id = Integer.parseInt(items[0]);
            	String gcode = items[1];
            	String type = items[2];
            	double x = Double.parseDouble(items[3]);
            	double y = Double.parseDouble(items[4]);
            	Facility school = new Facility(id, x, y, gcode, 0);
                City city = japan.getCity(gcode);
                if (city != null) {
	                switch (type) {
	                case("16001"):city.addSchools(ELabor.PRIMARY_SCHOOL, school);break;
	                case("16002"):city.addSchools(ELabor.SECONDARY_SCHOOL, school);break;
	                case("16003"):city.addSchools(ELabor.SECONDARY_SCHOOL, school);break;
	                case("16004"):city.addSchools(ELabor.HIGH_SCHOOL, school);break;
	                case("16005"):city.addSchools(ELabor.HIGH_SCHOOL, school);break;
	                case("16006"):city.addSchools(ELabor.JUNIOR_COLLEGE, school);break;
	                case("16007"):city.addSchools(ELabor.COLLEGE, school);break;
	                default:continue;
	                }
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load school data: " + filename, e);
        }
		return 1;
	}

	public static int loadCityData(String filename, Country japan){
		int lineNo = 0;
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line = br.readLine();
            lineNo = 1;
            if (line == null) {
            	throw new IllegalArgumentException("Empty city data file: " + filename);
            }
            while ((line = br.readLine()) != null) {
            	lineNo++;
            	String[] items = line.split(",", -1);
            	if (items.length < 8) {
            		throw new IllegalArgumentException(
            				"Expected at least 8 columns, got " + items.length);
            	}
            	String gcode = items[0];
            	boolean daitoshi;
            	if ("t".equals(items[1])) {
            		daitoshi = true;
            	} else if ("f".equals(items[1])) {
            		daitoshi = false;
            	} else {
            		throw new IllegalArgumentException(
            				"Invalid metro flag '" + items[1] + "' (expected 't' or 'f')");
            	}
            	EPTCity ptcity = daitoshi ? EPTCity.BIG3 : EPTCity.NO_BIG3;
        
            	double city_pop = Double.parseDouble(items[2]);
            	ECity type = ECity.UNDER10;
            	if (city_pop >= 500000) {
            		type = ECity.UPPER50;
            	}else if (city_pop >= 100000) {
            		type = ECity.UPPER10; // UPPER50->UPPER10
            	}
            	double area = Double.parseDouble(items[3]);
            	double pop_ratio = Double.parseDouble(items[4]);
            	double office_ratio = Double.parseDouble(items[5]);
            	double lon = Double.parseDouble(items[6]);
            	double lat = Double.parseDouble(items[7]);
            	new City(japan, gcode, ptcity, 
            			type, area, pop_ratio, office_ratio,
            			new LonLat(lon, lat));
            }
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to load city data: " + filename + " at row " + lineNo + ": " + e.getMessage(), e);
        }
		return 1;
	}

	public static int loadHospitalData(String filename, Country japan) {
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            br.readLine();
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	String gcode = items[0];
            	double lon = Double.parseDouble(items[1]);
            	double lat = Double.parseDouble(items[2]);
            	int type = Integer.parseInt(items[3]);
            	
            	Mesh mesh = MeshUtils.createMesh(3, lon, lat);
            	String mcode = mesh.getCode();
          
            	City city = japan.getCity(gcode);
            	if (city != null) {
            		GMesh gmesh = city.hasMesh(mcode) ? city.getMesh(mcode) : new GMesh(mesh);
            		double capacity = type != 1 ? 30 : 200;
            		Facility fac = new Facility(0, lon, lat, gcode, capacity);
            		gmesh.addHospital(fac);
            		city.addMesh(gmesh);
            	}
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load hospital data: " + filename, e);
        }
		return 1;
	}

	/** Telepoint rows (TelePointDB: restaurants and retail) have 22 fields: admin code in 7, lon in 20, lat in 21. */
	static final int TELEPOINT_FIELDS = 22;

	public static void loadRestaurantData(String filename, Country japan) throws FactoryException {
		loadTelepointData(filename, japan, "restaurant", GMesh::addRestaurant);
	}

	public static void loadRetailData(String filename, Country japan) throws FactoryException {
		loadTelepointData(filename, japan, "retail", GMesh::addRetail);
	}

	/**
	 * Reads a Telepoint file as CSV, in file order, and adds each row whose admin code is a city of {@code japan}
	 * to that city's third-level mesh. A field may be quoted and hold commas: city_retail.csv has 666 such rows,
	 * with the comma in DNKN. Splitting on every comma moved their admin code out of column 7, so they were
	 * dropped without a word (record 19 of the V3.3 plain steps). A row that does not have exactly 22 fields (a
	 * blank line has one) or whose LON or LAT is not a number stops the load, naming the row; a short row used to
	 * be skipped and a long one read shifted. A load that stops leaves the shops of the rows before it in place.
	 */
	private static void loadTelepointData(String filename, Country japan, String kind,
			BiConsumer<GMesh, Facility> add) throws FactoryException {
		CoordinateReferenceSystem sourceCRS = CRS.decode("EPSG:4301"); // Tokyo datum, as Telepoint gives it
		CoordinateReferenceSystem targetCRS = CRS.decode("EPSG:4326");
		MathTransform transform = CRS.findMathTransform(sourceCRS, targetCRS, true);

		GeometryFactory geometryFactory = (GeometryFactory) JTSFactoryFinder.getGeometryFactory();

		// RFC4180 is DEFAULT except that a blank line is a record (of one field), so it fails the field count.
		try (CSVParser parser = CSVParser.parse(Paths.get(filename), StandardCharsets.UTF_8, CSVFormat.RFC4180)) {
			boolean header = true;
			for (CSVRecord row : parser) {
				if (header) {
					header = false;
					continue;
				}
				if (row.size() != TELEPOINT_FIELDS) {
					throw new IllegalArgumentException("row " + row.getRecordNumber() + " (the header is row 1): expected "
							+ TELEPOINT_FIELDS + " fields, got " + row.size());
				}
				String gcode = row.get(7);  // admin code (Telepoint uses 4-digit for prefs 01-09)
				if (gcode.length() == 4 && Character.isDigit(gcode.charAt(0))) {
					gcode = "0" + gcode;
				}
				double lon;
				double lat;
				try {
					lon = Double.parseDouble(row.get(20));
					lat = Double.parseDouble(row.get(21));
				} catch (NumberFormatException e) {
					throw new IllegalArgumentException("row " + row.getRecordNumber()
							+ " (the header is row 1): LON or LAT is not a number", e);
				}

				Point point = geometryFactory.createPoint(new Coordinate(lat, lon));
				// Transform point to the target CRS
				Point transformedPoint = (Point) JTS.transform(point, transform);

				// Extract transformed coordinates
				double transformedLon = transformedPoint.getCoordinate().y;
				double transformedLat = transformedPoint.getCoordinate().x;

				Mesh mesh = MeshUtils.createMesh(3, transformedLon, transformedLat);
				String mcode = mesh.getCode();

				City city = japan.getCity(gcode);
				if (city != null) {
					GMesh gmesh = city.hasMesh(mcode) ? city.getMesh(mcode) : new GMesh(mesh);
					double capacity = 10000;
					Facility fac = new Facility(0, transformedLon, transformedLat, gcode, capacity);
					add.accept(gmesh, fac);
					city.addMesh(gmesh);
				}
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed to load " + kind + " data: " + filename, e);
		}
	}

	public static int loadZenrinTatemono(String filename, Country japan, int scale){
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            br.readLine();
            int counter = 0;
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	String gcode = String.valueOf(items[0]);
            	double lon = Double.valueOf(items[1]);
            	double lat = Double.valueOf(items[2]);
            	double capacity = Double.valueOf(items[3]);
            	
            	Mesh mesh = MeshUtils.createMesh(3, lon, lat);
            	String mcode = mesh.getCode();
            	
            	if (counter++ % scale == 0) {
	            	City city = japan.getCity(gcode);
	            	if (city != null) {
	            		GMesh gmesh = city.hasMesh(mcode) ? city.getMesh(mcode) : new GMesh(mesh);
	            		Facility fac = new Facility(0, lon, lat, gcode, capacity);
	            		gmesh.addFacility(fac);
	            		city.addMesh(gmesh);
	            	}
            	}
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load Zenrin tatemono data: " + filename, e);
        }
		return 1;
	}

	public static int loadEconomicCensus(String filename, Country japan){
		try (BufferedReader br = new BufferedReader(new FileReader(filename))){
            String line;
            br.readLine();
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	String mcode = items[0];
            	String gcode = items[1];
            	List<Double> values = new ArrayList<>();
         
            	for (int i = 2; i < items.length; i++){
            		values.add(Double.valueOf(items[i]));
            	}
            	
            	Mesh mesh = MeshUtils.createMesh(mcode);
            	City city = japan.getCity(gcode);
               	if (city != null) {
               		GMesh gmesh = city.hasMesh(mcode) ? city.getMesh(mcode) : new GMesh(mesh);
               		if (gmesh.getEconomics().isEmpty()) {
               			gmesh.setEconomics(values);
               		}
               		city.addMesh(gmesh);
               	}
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to load economic census: " + filename, e);
        }
		return 1;
	}

	/**
	 * Apportions duplicated 1-km {@code mesh_ecensus.csv} employee vectors across shared border municipalities
	 * (Calibration Scope §3.4).
	 *
	 * <p>In {@code mesh_ecensus.csv}, a 1-km JIS L3 mesh crossing {@code k >= 2} municipal boundaries appears once per
	 * touching {@code (mcode, gcode)} with the identical unsplit 1-km mesh employee totals (1.729x across Tokyo's 23
	 * wards). For every mesh {@code m} that appears under {@code k >= 2} distinct {@code gcode}s in
	 * {@code ecensusFilename} whose rows carry identical values (within {@code 1e-6}; pre-split meshes with distinct
	 * non-equal rows are left untouched), each loaded {@code (m, g)} {@link GMesh} in {@code japan} has its economics
	 * vector scaled by {@code B_{m,g} / sum_{g'} B_{m,g'}} where {@code B_{m,g'}} is the summed positive building
	 * capacity of municipality {@code g'} inside mesh {@code m} from {@code tatemonoFilename} (sampled at
	 * {@code tatemonoScale}), falling back to {@code 1.0 / k} when {@code sum_{g'} B_{m,g'} == 0}. Because weights are
	 * computed over all touching municipalities in the files rather than only the subset loaded in {@code japan},
	 * single-ward and prefecture-border runs also receive their true municipal share.
	 *
	 * @return number of loaded {@code (mcode, gcode)} {@link GMesh} instances whose economics vector was apportioned
	 */
	public static int apportionSharedMeshEconomics(
			String ecensusFilename,
			String tatemonoFilename,
			Country japan,
			int tatemonoScale) {
		if (tatemonoScale <= 0) {
			throw new IllegalArgumentException("tatemonoScale must be >= 1, got: " + tatemonoScale);
		}
		Map<String, LinkedHashMap<String, List<Double>>> rowsByMesh = new LinkedHashMap<>();
		try (BufferedReader br = new BufferedReader(new FileReader(ecensusFilename))) {
			String line = br.readLine();
			if (line == null) {
				return 0;
			}
			while ((line = br.readLine()) != null) {
				String[] items = line.split(",");
				String mcode = items[0];
				String gcode = items[1];
				List<Double> values = new ArrayList<>(Math.max(0, items.length - 2));
				for (int i = 2; i < items.length; i++) {
					double val = Double.parseDouble(items[i]);
					if (!Double.isFinite(val) || val < 0.0) {
						throw new IllegalArgumentException(
								"Non-finite or negative economic census value at mesh=" + mcode
										+ ", city=" + gcode + ", col=" + i + ": " + items[i]);
					}
					values.add(val);
				}
				rowsByMesh.computeIfAbsent(mcode, k -> new LinkedHashMap<>()).putIfAbsent(gcode, values);
			}
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException("Failed to read economic census for shared-mesh apportionment: " + ecensusFilename, e);
		}

		Set<String> duplicatedSharedMeshes = new LinkedHashSet<>();
		for (Map.Entry<String, LinkedHashMap<String, List<Double>>> entry : rowsByMesh.entrySet()) {
			LinkedHashMap<String, List<Double>> byCity = entry.getValue();
			if (byCity.size() < 2) {
				continue;
			}
			List<Double> first = null;
			boolean allEqual = true;
			for (List<Double> vec : byCity.values()) {
				if (first == null) {
					first = vec;
				} else if (!vectorsEqualWithin(first, vec, 1e-6)) {
					allEqual = false;
					break;
				}
			}
			if (allEqual) {
				duplicatedSharedMeshes.add(entry.getKey());
			}
		}
		if (duplicatedSharedMeshes.isEmpty()) {
			return 0;
		}

		Map<String, Map<String, Double>> bldgCapByMeshCity = new HashMap<>();
		try (BufferedReader br = new BufferedReader(new FileReader(tatemonoFilename))) {
			br.readLine();
			String line;
			int counter = 0;
			while ((line = br.readLine()) != null) {
				if (counter++ % tatemonoScale != 0) {
					continue;
				}
				String[] items = line.split(",");
				String gcode = items[0];
				double lon = Double.parseDouble(items[1]);
				double lat = Double.parseDouble(items[2]);
				double cap = Double.parseDouble(items[3]);
				if (!(Double.isFinite(cap) && cap > 0.0)) {
					continue;
				}
				String mcode = MeshUtils.createMesh(3, lon, lat).getCode();
				if (!duplicatedSharedMeshes.contains(mcode)) {
					continue;
				}
				LinkedHashMap<String, List<Double>> touching = rowsByMesh.get(mcode);
				if (touching != null && touching.containsKey(gcode)) {
					bldgCapByMeshCity
							.computeIfAbsent(mcode, k -> new HashMap<>())
							.merge(gcode, cap, Double::sum);
				}
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed to read Zenrin tatemono for shared-mesh apportionment: " + tatemonoFilename, e);
		}

		int apportionedCount = 0;
		for (String mcode : duplicatedSharedMeshes) {
			LinkedHashMap<String, List<Double>> touching = rowsByMesh.get(mcode);
			int k = touching.size();
			Map<String, Double> caps = bldgCapByMeshCity.getOrDefault(mcode, Map.of());
			double totalCap = 0.0;
			for (String gcode : touching.keySet()) {
				totalCap += caps.getOrDefault(gcode, 0.0);
			}
			for (String gcode : touching.keySet()) {
				City city = japan.getCity(gcode);
				if (city == null || !city.hasMesh(mcode)) {
					continue;
				}
				GMesh gmesh = city.getMesh(mcode);
				List<Double> rawEcon = touching.get(gcode);
				if (rawEcon == null || rawEcon.isEmpty() || gmesh.getEconomics().isEmpty()) {
					continue;
				}
				double weight = (totalCap > 0.0)
						? (caps.getOrDefault(gcode, 0.0) / totalCap)
						: (1.0 / (double) k);
				List<Double> scaled = new ArrayList<>(rawEcon.size());
				for (Double v : rawEcon) {
					scaled.add(v * weight);
				}
				gmesh.setEconomics(scaled);
				apportionedCount++;
			}
		}
		return apportionedCount;
	}

	private static boolean vectorsEqualWithin(List<Double> a, List<Double> b, double tol) {
		if (a.size() != b.size()) {
			return false;
		}
		for (int i = 0; i < a.size(); i++) {
			double va = a.get(i);
			double vb = b.get(i);
			if (!Double.isFinite(va) || !Double.isFinite(vb) || Math.abs(va - vb) > tol) {
				return false;
			}
		}
		return true;
	}

}
