package com.crroar.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

public class ScanSetupTest {

    /** SupportedScanConfig as Creality Scan 1.4.3 sent it for a CR-Scan Otter (mirror session 2026-11-06). */
    static final String OTTER = "{\"blue_light\": {\"support\": false}, \"infrared\": {"
            + "\"face\": {\"fuse_modes\": {\"geo\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}, \"marker\": {\"support\": false}, \"markerless\": {\"support\": false}, \"rgbd\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}}, \"support\": true}, "
            + "\"human\": {\"fuse_modes\": {\"geo\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}, \"marker\": {\"support\": false}, \"markerless\": {\"support\": false}, \"rgbd\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}}, \"support\": true}, "
            + "\"obj_big\": {\"fuse_modes\": {\"geo\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}, \"marker\": {\"accuracy\": [false, true], \"fov\": [true, false], \"support\": true}, \"markerless\": {\"support\": false}, \"rgbd\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}}, \"support\": true}, "
            + "\"obj_medium\": {\"fuse_modes\": {\"geo\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}, \"marker\": {\"accuracy\": [false, true], \"fov\": [true, false], \"support\": true}, \"markerless\": {\"support\": false}, \"rgbd\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}}, \"support\": true}, "
            + "\"obj_small\": {\"fuse_modes\": {\"geo\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}, \"marker\": {\"accuracy\": [false, true], \"fov\": [true, false], \"support\": true}, \"markerless\": {\"support\": false}, \"rgbd\": {\"accuracy\": [true, true], \"fov\": [true, false], \"support\": true}}, \"support\": true}, "
            + "\"ref_rod\": false, \"remove_plane\": true, \"remove_turntable\": true, \"scan_type\": [true, false, true], \"support\": true, \"texture\": [true, false]}, \"pid\": 1754}";
    /** AppliedScanParams from the same session: big object, high accuracy, texture (RGBD). */
    static final String APPLIED = "{\"1\":0,\"2\":0,\"3\":0,\"4\":3,\"5\":1,\"6\":1,\"7\":0,\"8\":0,\"9\":0,\"10\":0,\"11\":0,\"12\":2}";

    @Test public void otterOptionsAndDefaults() throws Exception {
        ScanSetup s = new ScanSetup(OTTER, new JSONObject(APPLIED));
        assertEquals(List.of(0), s.projections());                 // infrared only
        assertEquals(List.of(0, 1, 2, 3, 4), s.modes());           // face, small, medium, big, human
        assertEquals(3, s.mode);                                    // big, from AppliedScanParams
        assertEquals(List.of(0, 1, 2), s.fuses());                  // geometry, texture, marker for objects
        assertEquals(1, s.fuse);
        assertEquals(List.of(0, 1), s.accuracies());
        assertEquals(List.of(0), s.fovs());                         // normal only: no choice to show
        assertTrue(s.valid());
    }

    @Test public void faceHasNoMarkersAndMarkersAreHighAccuracyOnly() throws Exception {
        ScanSetup s = new ScanSetup(OTTER, new JSONObject(APPLIED));
        s.fuse = 2;                                                 // marker
        s.accuracy = 0;                                             // fast: not allowed with markers
        s.fix();
        assertEquals(List.of(1), s.accuracies());
        assertEquals(1, s.accuracy);
        s.mode = 0;                                                 // face: no marker mode
        s.fix();
        assertEquals(List.of(0, 1), s.fuses());
        assertEquals(1, s.fuse);                                    // falls to the last allowed
        assertTrue(s.valid());
    }

    @Test public void paramsCarryOnlyChosenSettings() throws Exception {
        ScanSetup s = new ScanSetup(OTTER, new JSONObject(APPLIED));
        s.mode = 1;
        s.fuse = 0;
        s.accuracy = 0;
        s.fix();
        JSONObject d = s.params().getJSONObject("DicDatas");
        assertEquals(0, d.getInt("3"));
        assertEquals(1, d.getInt("4"));
        assertEquals(0, d.getInt("6"));
        assertEquals(0, d.getInt("5"));
        assertEquals(0, d.getInt("7"));
        assertEquals(0, d.getInt("1"));
    }

    @Test public void objectColorOnlyInMarkerMode() throws Exception {
        ScanSetup s = new ScanSetup(OTTER, new JSONObject(APPLIED));   // texture alignment
        assertTrue(s.materials().isEmpty());
        assertTrue(!s.params().getJSONObject("DicDatas").has("12"));
        s.fuse = ScanSetup.FUSE_MARKER;
        s.material = 1;                                                 // black
        s.fix();
        assertEquals(List.of(0, 1, 2, 3), s.materials());
        assertEquals(1, s.params().getJSONObject("DicDatas").getInt("12"));
    }

    @Test public void worksWithoutAppliedParams() throws Exception {
        ScanSetup s = new ScanSetup(new JSONObject(OTTER), null);
        assertTrue(s.valid());
    }

    /** Real SupportedScanConfig captured from Creality Scan 4.3.5 for CR-Scan Raptor Pro Max (pid 3089). */
    static final String RAPTOR_PRO_MAX = "{\"blue_light\":{\"fov\":[true,false],\"fuse_modes\":[false,false,true,true],"
            + "\"light_type\":[true,true,false],\"ref_rod\":false,\"remove_plane\":true,\"remove_turntable\":false,"
            + "\"scan_type\":[true,true,true],\"support\":true,\"texture\":[true,true],"
            + "\"voxel_size\":{\"default\":\"0.15\",\"max\":\"2.00\",\"min\":\"0.10\"}},\"infrared\":{"
            + "\"face\":{\"fuse_modes\":{\"geo\":{\"accuracy\":[false,true],\"fov\":[true,false],\"support\":true},"
            + "\"marker\":{\"support\":false},\"markerless\":{\"support\":false},"
            + "\"rgbd\":{\"accuracy\":[false,true],\"fov\":[true,false],\"support\":true}},\"support\":true},"
            + "\"obj_medium\":{\"fuse_modes\":{\"geo\":{\"accuracy\":[false,true],\"fov\":[true,false],\"support\":true},"
            + "\"marker\":{\"support\":false},\"markerless\":{\"support\":false},"
            + "\"rgbd\":{\"accuracy\":[false,true],\"fov\":[true,false],\"support\":true}},\"support\":true},"
            + "\"support\":true,\"texture\":[true,false]},\"pid\":3089}";

    @Test public void raptorProMaxSupportsBothInfraredAndFlatBlueLaserConfig() throws Exception {
        ScanSetup s = new ScanSetup(RAPTOR_PRO_MAX, null);
        assertEquals(List.of(0, 1), s.projections());               // both Infrared and Blue Laser
        s.projection = 1;                                           // switch to Blue Laser
        s.fix();
        assertTrue(s.valid());
        assertTrue(s.modes().isEmpty());                            // flat blue_light has no object-size modes
        assertEquals(List.of(2, 3), s.fuses());                     // Marker, Markerless
        assertEquals(List.of(0, 1), s.lightTypes());                // Parallel lines, Cross lines
        assertEquals(List.of(0, 1), s.textures());                  // With / Without texture
        s.fuse = ScanSetup.FUSE_MARKER;
        s.lightType = 1;                                            // Cross lines
        s.fix();
        JSONObject d = s.params().getJSONObject("DicDatas");
        assertEquals(1, d.getInt("3"));                             // Blue Laser
        assertTrue(!d.has("4"));                                    // no mode key for flat blue_light
        assertEquals(2, d.getInt("6"));                             // Marker
        assertEquals(1, d.getInt("9"));                             // Cross lines
        assertEquals(0, d.getInt("12"));                            // Object material
        assertTrue(s.hasVoxelSize());
        assertEquals(0.15, d.getDouble("8"), 1e-6);                 // default voxel size from SupportedScanConfig
    }

    /** Real scan.paramsSync DicDatas captured from Creality Scan 4.3.5 on CR-Scan Raptor Pro Max (Blue Laser). */
    static final String SYNC_BLUE_LASER = "{\"Projection\":{\"UIState\":1,\"ValueType\":1,\"Value\":1,\"Options\":[1,0]},"
            + "\"FuseMode\":{\"UIState\":3,\"ValueType\":1,\"Value\":2,\"Options\":[]},"
            + "\"ScanFov\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"ScanType\":{\"UIState\":1,\"ValueType\":1,\"Value\":0,\"Options\":[0,2]},"
            + "\"LightType\":{\"UIState\":1,\"ValueType\":1,\"Value\":1,\"Options\":[1,0]},"
            + "\"PostTexture\":{\"UIState\":1,\"ValueType\":1,\"Value\":1,\"Options\":[0,1]},"
            + "\"PlaneRemove\":{\"UIState\":1,\"ValueType\":4,\"Value\":false,\"Options\":[0,1]},"
            + "\"ScanMode\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"Accuracy\":{\"UIState\":3,\"ValueType\":1,\"Value\":1,\"Options\":[]},"
            + "\"ObjectMaterial\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"VoxelSize\":{\"UIState\":1,\"ValueType\":2,\"Value\":0.5,\"Range\":{\"Min\":0.1,\"Max\":2.0},\"Constraint\":{\"Step\":0.05}}}";

    /** Real scan.paramsSync DicDatas captured from Creality Scan 4.3.5 on CR-Scan Raptor Pro Max (Infrared). */
    static final String SYNC_INFRARED = "{\"Projection\":{\"UIState\":1,\"ValueType\":1,\"Value\":0,\"Options\":[1,0]},"
            + "\"FuseMode\":{\"UIState\":1,\"ValueType\":1,\"Value\":0,\"Options\":[0,1]},"
            + "\"ScanFov\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"ScanType\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"LightType\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"PostTexture\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"PlaneRemove\":{\"UIState\":1,\"ValueType\":4,\"Value\":true,\"Options\":[0,1]},"
            + "\"ScanMode\":{\"UIState\":1,\"ValueType\":1,\"Value\":2,\"Options\":[0,1,2,3,4]},"
            + "\"Accuracy\":{\"UIState\":3,\"ValueType\":1,\"Value\":1,\"Options\":[]},"
            + "\"ObjectMaterial\":{\"UIState\":3,\"ValueType\":1,\"Value\":0,\"Options\":[]},"
            + "\"VoxelSize\":{\"UIState\":3,\"ValueType\":2,\"Value\":0.0,\"Range\":{\"Min\":0.1,\"Max\":2.0},\"Constraint\":{\"Step\":0.05}}}";

    @Test public void raptorProMaxParamsSyncDistinguishesBlueLaserAndInfrared() throws Exception {
        java.util.Map<Integer, JSONObject> byProj = new java.util.HashMap<>();
        JSONObject blue = new JSONObject(SYNC_BLUE_LASER);
        JSONObject ir = new JSONObject(SYNC_INFRARED);
        byProj.put(ScanSetup.PROJ_BLUE_LASER, blue);
        byProj.put(ScanSetup.PROJ_INFRARED, ir);

        // Starts in Blue Laser from live paramsSync even when AppliedScanParams is null
        ScanSetup s = new ScanSetup(RAPTOR_PRO_MAX, null, blue, byProj);
        assertEquals(ScanSetup.PROJ_BLUE_LASER, s.projection);
        assertEquals(List.of(1, 0), s.projections());               // Blue Laser first, Infrared second
        assertEquals(List.of(1, 0), s.lightTypes());                // Cross, Parallel
        assertEquals(1, s.lightType);
        assertEquals(List.of(0, 2), s.scanTypes());                 // Point cloud fused, Marker framework
        assertEquals(List.of(2), s.fuses());                        // hidden UIState=3 locked to Marker
        assertTrue(s.materials().isEmpty());                        // ObjectMaterial UIState=3 hidden
        assertTrue(s.hasVoxelSize());
        assertEquals(0.5, s.voxelSize, 1e-6);
        assertEquals(0.05, s.voxelStep(), 1e-6);
        assertTrue(s.hasPlaneRemove());
        assertTrue(!s.planeRemove);

        JSONObject bd = s.params().getJSONObject("DicDatas");
        assertEquals(1, bd.getInt("3"));                            // Blue Laser
        assertEquals(1, bd.getInt("9"));                            // Cross lines
        assertEquals(0, bd.getInt("10"));                           // Point cloud fused
        assertEquals(2, bd.getInt("6"));                            // Marker
        assertEquals(0.5, bd.getDouble("8"), 1e-6);                 // VoxelSize 0.5 mm
        assertEquals(1, bd.getInt("1"));                            // No texture
        assertEquals(false, bd.getBoolean("101"));                  // PlaneRemove false
        assertTrue(!bd.has("12"));                                  // ObjectMaterial hidden

        // Switch to Infrared: Blue Laser controls disappear, Infrared controls appear with cached values
        s.setProjection(ScanSetup.PROJ_INFRARED);
        assertTrue(s.valid());
        assertEquals(List.of(0, 2), s.modes());                     // RAPTOR_PRO_MAX fixture has face + obj_medium
        assertEquals(2, s.mode);
        assertEquals(List.of(0, 1), s.fuses());                     // Geometry, Texture
        assertTrue(s.lightTypes().isEmpty());
        assertTrue(s.scanTypes().isEmpty());
        assertTrue(!s.hasVoxelSize());
        assertTrue(s.planeRemove);                                  // restored from SYNC_INFRARED

        JSONObject id = s.params().getJSONObject("DicDatas");
        assertEquals(0, id.getInt("3"));                            // Infrared
        assertEquals(2, id.getInt("4"));                            // Medium
        assertEquals(0, id.getInt("6"));                            // Geometry
        assertEquals(true, id.getBoolean("101"));                   // PlaneRemove true
        assertTrue(!id.has("8"));                                   // no VoxelSize in Infrared
        assertTrue(!id.has("9"));                                   // no LightType in Infrared
        assertTrue(!id.has("10"));                                  // no ScanType in Infrared
    }

    @Test public void nanVoxelSizeClampsAndLockedFieldsPinToValue() throws Exception {
        ScanSetup s = new ScanSetup(RAPTOR_PRO_MAX, null);
        s.projection = ScanSetup.PROJ_BLUE_LASER;
        s.voxelSize = Double.NaN;
        s.fix();
        assertTrue(Double.isFinite(s.voxelSize));
        assertEquals(0.15, s.voxelSize, 1e-6);

        JSONObject lockedSync = new JSONObject(SYNC_BLUE_LASER);
        lockedSync.getJSONObject("LightType").put("UIState", ScanSetup.UI_LOCKED).put("Value", 0);
        ScanSetup locked = new ScanSetup(RAPTOR_PRO_MAX, null, lockedSync, null);
        assertEquals(List.of(0), locked.lightTypes());
        assertEquals(0, locked.lightType);
    }

    /** Leftovers of a blue-laser scanner used before must not bring the choice back either. */
    @Test
    public void aScannerWithoutBlueLaserIsNeverOfferedIt() throws Exception {
        String ir = "\"infrared\":{\"support\":true,\"obj_small\":{\"support\":true,\"fuse_modes\":{\"geo\":{\"support\":true,"
                + "\"accuracy\":[false,true],\"fov\":[true,false]}}}}";
        String[] configs = {
                "{" + ir + "}",
                "{" + ir + ",\"blue_light\":null}",
                "{" + ir + ",\"blue_light\":{\"support\":false,\"fuse_modes\":[false,false,true,true],\"light_type\":[true,true,false]}}",
                "{" + ir + ",\"blue_light\":{\"fuse_modes\":[false,false,true,true],\"light_type\":[true,true,false]}}",
                "{" + ir + ",\"blue_light\":{\"support\":true,\"fuse_modes\":[false,false,false,false],\"light_type\":[true,true,false]}}"};
        JSONObject applied = new JSONObject("{\"3\":1,\"6\":2,\"9\":1}");
        for (String cfg : configs) for (int ui = 0; ui <= 3; ui++) for (boolean preview : new boolean[]{false, true}) {
            JSONObject blue = new JSONObject("{\"Projection\":{\"UIState\":" + ui + ",\"Value\":1,\"Options\":[1,0]},"
                    + "\"FuseMode\":{\"UIState\":1,\"Value\":2,\"Options\":[2,3]},\"LightType\":{\"UIState\":1,\"Value\":1,\"Options\":[0,1]}}");
            java.util.Map<Integer, JSONObject> old = new java.util.HashMap<>();
            old.put(ScanSetup.PROJ_BLUE_LASER, blue);
            ScanSetup s = new ScanSetup(cfg, applied, blue, old, preview);
            String at = cfg + " ui " + ui + " preview " + preview;
            assertFalse(at, s.projections().contains(ScanSetup.PROJ_BLUE_LASER));
            assertEquals(at, ScanSetup.PROJ_INFRARED, s.projection);
            assertEquals(at, 0, s.params().getJSONObject("DicDatas").getInt("3"));
        }
    }
}
