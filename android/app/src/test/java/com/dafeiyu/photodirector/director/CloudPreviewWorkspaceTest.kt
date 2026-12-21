package com.dafeiyu.photodirector.director

import com.dafeiyu.photodirector.guidance.NormalizedBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudPreviewWorkspaceTest {

    private val box1 = NormalizedBox(0.30, 0.14, 0.70, 0.86)
    private val box2 = NormalizedBox(0.18, 0.14, 0.58, 0.86)

    private fun workspaceWithAssets(): CloudPreviewWorkspace {
        val ws = CloudPreviewWorkspace(sessionId = "sess-cloud")
        ws.setSubjectPhoto(
            SubjectPhotoAsset(
                assetId = "subj-a1",
                filePath = "/tmp/subject.jpg",
                sha256 = "aaaa1111",
                width = 1080,
                height = 1920,
                importedAtMs = 1000L,
            )
        )
        ws.setSceneSnapshot(
            SceneSnapshotAsset(
                assetId = "scene-s1",
                filePath = "/tmp/scene.jpg",
                sha256 = "bbbb2222",
                width = 480,
                height = 640,
                cameraEpochId = "cam-0-epoch-1",
                geometryRevision = 1L,
                capturedAtMs = 1100L,
            )
        )
        return ws
    }

    @Test
    fun requiresBothSubjectPhotoAndFreshSceneSnapshotBeforeBuildingRequest() {
        val ws = CloudPreviewWorkspace(sessionId = "sess-empty")
        assertNull(ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-1", 1L))

        ws.setSubjectPhoto(SubjectPhotoAsset("subj-1", "/tmp/s.jpg", "aa", 100, 200, 1L))
        assertNull(ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-1", 1L))
    }

    @Test
    fun acceptsMatchingSucceededResponseAndRejectsStaleOrSupersededLateResponses() {
        val ws = workspaceWithAssets()

        val req1 = ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-1", 1L)!!
        assertEquals(1, req1.requestRevision)
        assertTrue(req1.toContractJson().contains("\"appearance_asset_id\":\"subj-a1\""))
        assertTrue(req1.toContractJson().contains("\"scene_asset_id\":\"scene-s1\""))
        assertTrue(req1.toContractJson().contains("\"control_image_asset_id\":\"half_body_front_relaxed.v1.openpose\""))

        // User quickly switches pose before req1 finishes -> req2 supersedes req1
        val req2 = ws.beginRequest(box2, "half_body_slight_turn", "v1", "cam-0-epoch-1", 1L)!!
        assertEquals(2, req2.requestRevision)

        // Late req1 response must be rejected (Rule 1 & 2 of C-cloud-preview-contract.md)
        val lateResp = CloudPreviewResponse(
            requestId = req1.requestId,
            requestRevision = req1.requestRevision,
            status = CloudPreviewStatus.SUCCEEDED,
            inputVersionsFingerprint = req1.inputVersionsFingerprint,
            modelId = "sdxl-1.0",
            weightsVersion = "v1",
            outputAssetId = "out-1",
            outputLocalPath = "/tmp/out1.jpg",
            outputExpiresInS = 300,
        )
        val lateDecision = ws.onResponse(lateResp)
        assertFalse(lateDecision.displayable)
        assertNull(ws.state.displayedPreviewPath)

        // Matching req2 response is accepted and displayed
        val freshResp = CloudPreviewResponse(
            requestId = req2.requestId,
            requestRevision = req2.requestRevision,
            status = CloudPreviewStatus.SUCCEEDED,
            inputVersionsFingerprint = req2.inputVersionsFingerprint,
            modelId = "sdxl-1.0",
            weightsVersion = "v1",
            outputAssetId = "out-2",
            outputLocalPath = "/tmp/out2.jpg",
            outputExpiresInS = 300,
        )
        val freshDecision = ws.onResponse(freshResp)
        assertTrue(freshDecision.displayable)
        assertEquals("/tmp/out2.jpg", ws.state.displayedPreviewPath)
        assertTrue(ws.state.aiPreviewWatermarkRequired)
    }

    @Test
    fun cameraOrGeometryChangeMarksSceneStaleAndClearsDisplayedPreview() {
        val ws = workspaceWithAssets()
        val req = ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-1", 1L)!!
        ws.onResponse(
            CloudPreviewResponse(
                requestId = req.requestId,
                requestRevision = req.requestRevision,
                status = CloudPreviewStatus.SUCCEEDED,
                inputVersionsFingerprint = req.inputVersionsFingerprint,
                modelId = "sdxl",
                weightsVersion = "v1",
                outputAssetId = "out-1",
                outputLocalPath = "/tmp/out1.jpg",
                outputExpiresInS = 120,
            )
        )
        assertNotNull(ws.state.displayedPreviewPath)

        ws.onCameraOrGeometryChanged("cam-0-epoch-2", 1L)
        assertTrue(ws.state.sceneSnapshotStale)
        assertNull(ws.state.displayedPreviewPath)
        // Cannot submit a cloud request with a stale scene snapshot
        assertNull(ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-2", 1L))
    }

    @Test
    fun unconfiguredAndFailedResponsesNeverDisplayPreviewAndRemainHonest() {
        val ws = workspaceWithAssets()
        val req = ws.beginRequest(box1, "half_body_front_relaxed", "v1", "cam-0-epoch-1", 1L)!!

        val uncfg = ws.onResponse(
            CloudPreviewResponse(
                requestId = req.requestId,
                requestRevision = req.requestRevision,
                status = CloudPreviewStatus.UNCONFIGURED,
                inputVersionsFingerprint = req.inputVersionsFingerprint,
                failureReason = "cloud_endpoint_not_configured",
            )
        )
        assertFalse(uncfg.displayable)
        assertNull(ws.state.displayedPreviewPath)
        assertEquals(CloudPreviewStatus.UNCONFIGURED, ws.state.status)
    }
}
