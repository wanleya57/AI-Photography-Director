package com.dafeiyu.photodirector.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class SpatialCoreTest {
    @Test
    fun geometryExactPiRotationRoundTripsExactlyAndMat3IsImmutable() {
        // F01 counterexample: R = [[0,-1,0],[-1,0,0],[0,0,-1]] (pi around (1,-1,0)/sqrt(2))
        val rPi = Mat3(
            doubleArrayOf(
                0.0, -1.0, 0.0,
                -1.0, 0.0, 0.0,
                0.0, 0.0, -1.0,
            )
        )
        val rotvec = rPi.toRotationVector()
        val reconstructed = Mat3.fromRotationVector(rotvec)
        for (r in 0..2) {
            for (c in 0..2) {
                assertEquals("R[$r,$c]", rPi[r, c], reconstructed[r, c], 1e-12)
            }
        }
        // Immutability check: mutating exported copy must not alter Mat3.IDENTITY
        val copy = Mat3.IDENTITY.toArrayCopy()
        copy[0] = 999.0
        assertEquals(1.0, Mat3.IDENTITY[0, 0], 1e-12)
    }

    @Test
    fun geometrySe3InverseComposeAndCvArMatchPythonFixtures() {
        val pAr = Vec3(0.4, -1.2, 2.5)
        val pCv = Geometry.arToCv(pAr)
        assertEquals(0.4, pCv.x, 1e-12)
        assertEquals(1.2, pCv.y, 1e-12)
        assertEquals(-2.5, pCv.z, 1e-12)
        assertEquals(pAr, Geometry.cvToAr(pCv))

        val r = Mat3.fromRotationVector(Vec3(0.1, -0.3, 0.2))
        val t = Se3Transform(r, Vec3(1.2, 0.5, -0.8))
        val id = t.compose(t.inverse())
        assertTrue(id.rotation.isRotation(1e-6))
        assertEquals(0.0, id.translation.norm(), 1e-9)

        val rel = Se3Transform.relative(t, t)
        assertEquals(0.0, rel.translation.norm(), 1e-9)
        assertEquals(0.0, rel.rotation.toRotationVector().norm(), 1e-9)
    }

    @Test
    fun mapTrackerRejectsCamera2OnlyBlankIdentityAndAnchorLoss() {
        val tracker = MapTracker("dev_b", "sess_01")
        val sample = ArPoseSample(
            frameId = "f1",
            timestampNs = 1_000_000_000L,
            clockId = "clk0",
            trackingStatus = TrackingStatus.TRACKING,
            cameraPoseWorld = Pose6D(0.0, 1.5, 2.0, 0.0, 0.0, 0.0, 1.0),
            anchorId = "anc_1",
            anchorPoseWorld = Pose6D(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0),
            arSessionEpochId = "ar_1",
            mapEpochId = "map_1",
        )
        assertFalse(tracker.update(sample, CapturePipelineMode.CAMERA2_ONLY).metricPoseValid)
        assertFalse(tracker.update(sample, CapturePipelineMode.ARCORE_SHARED, TrackingStatus.PAUSED).metricPoseValid)
        assertFalse(MapTracker("", "sess").update(sample, CapturePipelineMode.ARCORE_SHARED).metricPoseValid)

        assertFalse(tracker.update(sample, CapturePipelineMode.ARCORE_SHARED).metricPoseValid)
        val arSnap = tracker.update(sample, CapturePipelineMode.ARCORE_SHARED, TrackingStatus.TRACKING)
        assertTrue(arSnap.metricPoseValid)
        assertNotNull(arSnap.tMapFromCameraAr)
        assertEquals(1.5, arSnap.tMapFromCameraAr!!.translation.y, 1e-9)
        assertFalse(tracker.update(sample, CapturePipelineMode.ARCORE_SHARED, TrackingStatus.TRACKING).metricPoseValid)
        val invalid = sample.copy(timestampNs = sample.timestampNs + 1, cameraPoseWorld = sample.cameraPoseWorld!!.copy(qw = 0.0))
        assertFalse(tracker.update(invalid, CapturePipelineMode.ARCORE_SHARED, TrackingStatus.TRACKING).metricPoseValid)
    }

    @Test
    fun rayPlaneRejectsAllNanCovarianceAndMatchesFiniteDifferenceJacobian() {
        val k = PinholeIntrinsics(1000.0, 1000.0, 500.0, 500.0, 1000, 1000)
        val mapId = MapIdentity("dev_b", "s1", "ar1", "m1", "a1")
        val snap = SpatialSceneSnapshot(
            frameId = "f1",
            timestampNs = 1_000_000_000L,
            clockId = "clk0",
            pipelineMode = CapturePipelineMode.ARCORE_SHARED,
            trackingStatus = TrackingStatus.TRACKING,
            mapIdentity = mapId,
            tMapFromCameraAr = Se3Transform(Mat3.IDENTITY, Vec3(0.0, 1.5, 2.5)),
            metricPoseValid = true,
            referenceTimestampNs = 1_000_000_000L,
        )
        val plane = GroundPlaneModel(Vec3(0.0, 2.0, 0.0), 0.0, true, TrackingStatus.TRACKING, mapId, 1_000_000_000L, "clk0")
        val cfg = RayPlaneConfig(calibrated = true, maxPoseAgeNs = 50_000_000L)

        // All-NaN covariance MUST be rejected (never valid=true, sigma=0!)
        val nanCov = Array(10) { DoubleArray(10) { Double.NaN } }
        val resNan = RayPlane.estimateGroundContact(0.5, 0.8, k, true, snap, plane, 1_010_000_000L, cfg, nanCov)
        assertFalse(resNan.valid)
        assertEquals("UNCERTAINTY_INVALID", resNan.reason)
        val indefinite = Array(10) { DoubleArray(10) }
        indefinite[0][1] = 1.0
        indefinite[1][0] = 1.0
        assertFalse(RayPlane.validateCovariance10x10(indefinite))

        val production = cfg.copy(productionMode = true)
        val zeroCov = Array(10) { DoubleArray(10) }
        val noSupport = RayPlane.estimateGroundContact(0.5, 0.8, k, true, snap, plane, 1_010_000_000L, production, zeroCov)
        assertEquals("PLANE_EVIDENCE_INCOMPLETE", noSupport.reason)
        val supportedPlane = plane.copy(supportVerticesMapM =
            listOf(Vec3(-1.0, 0.0, -4.0), Vec3(1.0, 0.0, -4.0), Vec3(1.0, 0.0, -1.0), Vec3(-1.0, 0.0, -1.0)))
        assertTrue(RayPlane.estimateGroundContact(0.5, 0.8, k, true, snap, supportedPlane, 1_010_000_000L, production, zeroCov).valid)
        assertEquals("OUTSIDE_TRUSTED_SUPPORT",
            RayPlane.estimateGroundContact(0.75, 0.8, k, true, snap, supportedPlane, 1_010_000_000L, production, zeroCov).reason)

        // Finite-difference Jacobian check
        val origin = Vec3(0.2, 1.6, 2.4)
        val ray = Vec3(-0.08, -0.55, -0.83).normalized()
        val normal = Vec3(0.02, 0.999, -0.01).normalized()
        val offset = 0.05
        val (_, _, jac) = RayPlane.intersectWithJacobian(origin, ray, normal, offset)
        val eps = 1e-6
        val base = doubleArrayOf(origin.x, origin.y, origin.z, ray.x, ray.y, ray.z, normal.x, normal.y, normal.z, offset)
        for (col in 0..9) {
            val plus = base.copyOf(); val minus = base.copyOf()
            plus[col] += eps; minus[col] -= eps
            val xp = RayPlane.intersectWithJacobian(Vec3(plus[0], plus[1], plus[2]), Vec3(plus[3], plus[4], plus[5]), Vec3(plus[6], plus[7], plus[8]), plus[9]).first
            val xm = RayPlane.intersectWithJacobian(Vec3(minus[0], minus[1], minus[2]), Vec3(minus[3], minus[4], minus[5]), Vec3(minus[6], minus[7], minus[8]), minus[9]).first
            val num = (xp - xm) * (1.0 / (2.0 * eps))
            assertEquals(num.x, jac[0][col], 1e-5)
            assertEquals(num.y, jac[1][col], 1e-5)
            assertEquals(num.z, jac[2][col], 1e-5)
        }
    }

    @Test
    fun angleWrapHandlesLargeAnglesInO1() {
        assertTrue(abs(Geometry.wrapAngleRad(1e9 * PI)) <= PI + 1e-9)
        assertTrue(abs(Geometry.wrapAngleRad(-3.0 * PI) - PI) < 1e-9)
    }
}
