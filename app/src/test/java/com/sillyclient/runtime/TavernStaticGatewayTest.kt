package com.sillyclient.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TavernStaticGatewayTest {
    @get:Rule val temp = TemporaryFolder()

    private fun asset(root: File, path: String, contents: String): File =
        root.resolve(path).apply {
            checkNotNull(parentFile).mkdirs()
            writeText(contents)
        }

    private fun TavernStaticGateway.Resource.text() = input.bufferedReader().use { it.readText() }

    @Test
    fun servesCurrentContentsFromTheLaunchedDirectoryAndDropsStaleSessions() {
        val oldDir = temp.newFolder("old")
        val newDir = temp.newFolder("new")
        val oldAsset = asset(oldDir, "public/a+b.js", "old")
        asset(oldDir, "public/a b.js", "space")
        asset(newDir, "public/a+b.js", "new")
        val old = TavernStaticGateway(oldDir)
        val fresh = TavernStaticGateway(newDir)
        var active: TavernStaticGateway? = old
        fun load(gateway: TavernStaticGateway) = gateway.openResource("/a+b.js") { active === gateway }?.text()
        assertEquals("old", load(old))
        oldAsset.writeText("updated")
        assertEquals("updated", load(old))
        active = fresh
        assertNull(load(old))
        assertEquals("new", load(fresh))
        active = null
        assertNull(load(fresh))
    }

    @Test
    fun honorsPublicAndUserPrecedenceWithoutCachingUserJson() {
        val root = temp.newFolder("server")
        val gateway = TavernStaticGateway(root)
        asset(root, "data/image.png", "shared")
        asset(root, "data/default-user/image.png", "user")
        val image = checkNotNull(gateway.openResource("/image.png") { true })
        assertEquals("user", image.text())
        assertTrue(image.userData)
        asset(root, "public/image.png", "public")
        val publicImage = checkNotNull(gateway.openResource("/image.png") { true })
        assertEquals("public", publicImage.text())
        assertFalse(publicImage.userData)
        asset(root, "data/default-user/settings.JSON", "user settings")
        assertNull(gateway.openResource("/settings.JSON") { true })
        asset(root, "public/settings.JSON", "public settings")
        assertEquals("public settings", gateway.openResource("/settings.JSON") { true }?.text())
    }

    @Test
    fun leavesDynamicAndAmbiguousPathsToTheBackendEvenIfFilesExist() {
        val root = temp.newFolder("server")
        val gateway = TavernStaticGateway(root)
        for (path in listOf("lib.js", "app/lib.js", "api/info", "css/user.css", "index.html",
            "scripts/extensions/third-party/demo/app.js", "thumbnail.png", "login", "socket.io/poll")) {
            asset(root, "public/$path", "backend")
            assertNull(path, gateway.openResource("/$path") { true })
        }
        asset(root, "private.txt", "server")
        assertNull(gateway.openResource("/../private.txt") { true })
        assertNull(gateway.openResource("/..\\private.txt") { true })
    }
}
