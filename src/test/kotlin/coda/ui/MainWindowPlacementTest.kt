// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import java.awt.Dimension
import java.awt.Frame
import java.awt.Insets
import java.awt.Rectangle
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.math.roundToInt
import kotlin.test.*

class MainWindowPlacementTest {
    @Test fun defaultDesktopLyricsLeaveThePlaybackBarReachable() {
        val area = Rectangle(0,0,1680,1050)
        val desired = placement(area,780,140,.5,.9)
        assertEquals(Rectangle(450,819,780,140),desired)
        val bottomBar = Rectangle(240,850,1200,69)
        assertEquals(Rectangle(450,702,780,140),avoidPlayer(area,desired,bottomBar))
        val spaceBelow = Rectangle(240,805,1200,70)
        assertEquals(Rectangle(450,883,780,140),avoidPlayer(area,desired,spaceBelow))
        assertEquals(desired,avoidPlayer(area,desired,Rectangle(0,830,400,80)))
        assertEquals(desired,avoidPlayer(area,desired,Rectangle(100,600,1200,140)))
    }

    @Test fun desktopLyricsStayInTheWorkAreaOnSecondaryAndSmallScreens() {
        val area = Rectangle(-1950,-350,1550,750)
        val desired = placement(area,780,140,.5,.9)
        val bar = Rectangle(-1810,260,1120,140)
        val shifted = avoidPlayer(area,desired,bar)
        assertTrue(area.contains(shifted))
        assertFalse(shifted.intersects(bar))
        assertEquals(desired.x,shifted.x)
        assertEquals(bar.y-8,shifted.y+shifted.height)
        val small = Rectangle(-490,150,480,190)
        val overlay = placement(small,780,140,.5,.9)
        assertEquals(150,avoidPlayer(small,overlay,Rectangle(-490,268,480,72)).y)
        assertEquals(200,avoidPlayer(small,overlay,Rectangle(-490,180,480,72)).y)
    }

    @Test fun decoratedFrameFitsScaledDesktop() {
        // OpenJDK supplies logical dimensions and logical taskbar insets.
        val expected = mapOf(
            1.0 to Dimension(1200,780), 1.25 to Dimension(1200,780),
            1.5 to Dimension(1200,680), 2.0 to Dimension(960,500)
        )
        for ((scale, size) in expected) {
            for ((width,height) in listOf(1920 to 1080,1366 to 768,1024 to 600)) {
                val desktop = Rectangle(0,0,(width / scale).roundToInt(),(height / scale).roundToInt())
                val area = workArea(desktop, Insets(0,0,40,0))
                val frame = MainBounds().restore(listOf(Area("primary",area,scale,scale)))
                assertTrue(area.contains(frame), "scale=$scale, area=$area, frame=$frame")
                if (width == 1920) assertEquals(size,frame.size)
            }
        }
    }

    @Test fun limitsSmallWorkAreaAndInvalidSavedValues() {
        val work = workArea(Rectangle(-1500,-200,540,360),Insets(30,20,20,20))
        assertEquals(Rectangle(-1480,-170,500,310),work)
        assertEquals(work.size,minimumFrame(work))
        val invalid = MainBounds(width = Int.MAX_VALUE,height = -1,x = 3.0,y = Double.NaN)
        assertEquals(work,invalid.restore(listOf(Area("new",work))))
        assertEquals(Rectangle(0,215,1000,370),invalid.restore(listOf(Area("big",Rectangle(0,0,1000,800)))))
    }

    @Test fun normalizedPositionSurvivesChangingDpiAndRemoval() {
        val large = Area("external",Rectangle(-1920,0,1920,1040))
        val normal = Rectangle(-1000,220,1000,600)
        val saved = MainBounds().record(large,normal,Frame.NORMAL)
        assertEquals(normal,saved.restore(listOf(large)))
        val small = Area("external",Rectangle(-1920,0,960,500),2.0,2.0)
        assertEquals(small.rect,saved.restore(listOf(small)))
        val primary = Area("laptop",Rectangle(0,30,1440,900))
        assertEquals(Rectangle(440,180,1000,600),saved.restore(listOf(primary)))
    }

    @Test fun prefersCurrentPeerWithinOverlappingScaledDisplays() {
        val first = Area("left",Rectangle(0,0,1200,840))
        val second = Area("right",Rectangle(1100,0,1000,640),2.0,2.0)
        val displays = listOf(first,second)
        val frame = Rectangle(620,30,560,370)
        assertEquals(second,displays.best(frame,second.id))
        assertEquals(first,displays.best(frame,"removed"))
        assertEquals(first,displays.best(Rectangle(-2000,0,800,600)))
    }

    @Test fun maximizedAndIconifiedDoNotReplaceFloatingSize() {
        val prefs = Preferences.userRoot().node("coda-window-test-" + UUID.randomUUID())
        try {
            prefs.putInt("width",800)
            prefs.putInt("height",600)
            val old = loadMainBounds(prefs)
            val screen = Area("main",Rectangle(0,0,1600,900))
            val max = old.record(screen,screen.rect,Frame.MAXIMIZED_BOTH)
            assertTrue(max.maximized)
            assertEquals(max,max.record(screen,Rectangle(),Frame.ICONIFIED))
            max.store(prefs)
            assertEquals(max,loadMainBounds(prefs))
            val normal = max.restore(listOf(screen))
            assertEquals(Rectangle(400,150,800,600),normal)
            assertFalse(max.record(screen,normal,Frame.NORMAL).maximized)
        } finally {
            prefs.removeNode()
        }
    }

    @Test fun manualCrossingKeepsPositionAndAvoidsHigherTaskbar() {
        val left = Area("left",Rectangle(0,0,1600,1000))
        val right = Area("right",Rectangle(1600,0,1200,700))
        val screens = listOf(left,right)
        val frame = Rectangle(1200,40,780,600)
        val fitted = MainBounds().restore(screens)
        assertEquals(frame,fitDragged(frame,left,screens,fitted))
        assertEquals(Rectangle(1200,100,780,600),
            fitDragged(Rectangle(1200,350,780,600),left,screens,fitted))
        assertEquals(fitted,fitDragged(frame,left,listOf(left),fitted))
        assertEquals(fitted,fitDragged(Rectangle(-200,-100,780,600),left,screens,fitted))
    }

    @Test fun snapRetainsHiddenBottomAndSideBordersButNotRealOverflow() {
        val screen = Area("main",Rectangle(0,0,1920,1032))
        val screens = listOf(screen)
        for (x in listOf(-7,953)) {
            val bounds = Rectangle(x,0,974,1039)
            assertEquals(bounds,fitDragged(bounds,screen,screens,screen.rect))
            assertEquals(screen.rect,fitDragged(Rectangle(x,0,974,1050),screen,screens,screen.rect))
        }
        assertEquals(screen.rect, fitDragged(Rectangle(50,0,974,1039),screen,screens,screen.rect))
    }

    @Test fun oversizeProgrammaticResizeRespectsTinyWorkArea() {
        val screen = Area("server",Rectangle(0,0,512,360),2.0,2.0)
        for (bounds in listOf(Rectangle(0,0,522,370), Rectangle(0,0,512,370),
            Rectangle(0,0,522,360), Rectangle(-10,0,522,360))) {
            val fallback = MainBounds().record(screen, bounds, Frame.NORMAL).restore(listOf(screen))
            assertEquals(screen.rect, fitDragged(bounds, screen, listOf(screen), fallback))
        }
    }

    @Test fun hiddenSnapBordersRemainOutsideSideTaskbar() {
        val screen = Area("main",workArea(Rectangle(-1440,0,1440,900), Insets(0,40,0,0)))
        val snapped = Rectangle(-1407,0,1414,900)
        assertEquals(snapped,fitDragged(snapped,screen,listOf(screen),screen.rect))
    }

    @Test fun mixedDpiSeamIsNotOffScreenSpace() {
        val left = Area("left",Rectangle(-1920,0,960,500),2.0,2.0)
        val right = Area("right",Rectangle(0,0,1920,1040))
        val screens = listOf(left,right)
        val frame = Rectangle(-1300,20,640,440)
        assertEquals(frame,fitDragged(frame,left,screens,left.rect))
        val onRight = Rectangle(-280,55,820,680)
        assertEquals(onRight,fitDragged(onRight,right,screens,right.rect))
    }
}
