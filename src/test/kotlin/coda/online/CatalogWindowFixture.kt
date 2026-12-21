// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Client
import coda.DesktopEvent
import coda.Diagnostics
import coda.showWindow
import coda.core.CollectionState
import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Selection
import coda.core.Song
import coda.library.Catalog
import coda.library.Entry
import coda.library.Task
import coda.plugins.*
import coda.system.WindowsSystem
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.math.sin
import kotlin.system.exitProcess

/** Manual Linux UI acceptance only. Fictional sources and accounts, no network or audio.
 * Start with the test runtime classpath and -Duser.home=<java.io.tmpdir>/plugins/window.
 * The real Client, QuickJS worker and desktop window render and mutate temporary state. */
object CatalogWindowFixture {
    private val base = File(System.getProperty("java.io.tmpdir"),"plugins/window")
    private const val account = "listener"
    @JvmStatic fun main(args: Array<String>) {
        check(System.getProperty("os.name") == "Linux" && System.getProperty("user.home") == base.path)
        check(base.canonicalFile == base)
        System.setProperty("java.util.prefs.userRoot",base.resolve("prefs").path)
        val data = Files.createTempDirectory(base.toPath(),"session-").toFile()
        System.setProperty("coda.data",data.path)
        val quit = base.resolve("quit").apply { delete() }
        val events = Channel<DesktopEvent>(16)
        fun stop() { events.trySend(DesktopEvent.Command("quit")) }
        val log = Diagnostics(data)
        println("受控离线验收数据，仅用于界面测试 · $data")
        WindowsSystem().use { system ->
            val host = PluginHost(data.resolve("plugins"),PluginCipher(ByteArray(32)))
            val art = data.resolve("pictures").apply { mkdirs() }
            for (id in listOf("dawn","dusk")) install(host,id,art)
            if (args.singleOrNull() == "search") prepareLibrary(data, host.list().first { it.id == "dawn" }.installation)
            Client(data,Path.of("/usr/bin"),system,log,host,::stop).use { client ->
                client.preferences.putBoolean("minimizeToTray",false)
                client.preferences.putBoolean("updates.automatic",false)
                client.preferences.putBoolean("hotkeys",false)
                client.preferences.putInt("disclaimer.acceptedVersion",1)
                client.preferences.putBoolean("onboarding.completed",true)
                runBlocking {
                    client.online.refresh()
                    val daily = client.online.browse("dawn","getDailySongs").songs
                    check(daily.size == 12 && client.online.comments(daily.first(),0,"hot").comments.isNotEmpty())
                    check(client.online.browse("dusk","getNewAlbums").entries.size == 8)
                    check(client.online.browse("dawn","getUserPlaylists").entries.size == 3)
                    check(client.cover(daily.first()) != null)
                    for (id in listOf("dawn", "dusk")) {
                        check(client.online.browse(id, "getUserAlbums").entries.size == 8)
                        check(client.online.browse(id, "getFollowedArtists").entries.size == 6)
                        val recent = client.online.browse(id, "getRecentSongs").songs
                        check(recent.size == 12 && recent.all { it.sourceId == id && it.accountId == account })
                        val cloud = client.online.browse(id, "getCloudTracks")
                        check(cloud.songs.size == 12 && cloud.files.size == 1)
                        check(cloud.songs.all { it.kind == "cloud" } && client.cover(cloud.songs.first()) != null)
                    }
                }
                println("QuickJS · 受控日推、评论、新专辑、目标歌单、云盘及离线封面已核验")
                thread(isDaemon=true) { while (!quit.exists()) Thread.sleep(250); stop() }
                showWindow(client,system,events,log,System.nanoTime())
            }
        }
        exitProcess(0)
    }

    private fun prepareLibrary(data: File, installation: String) {
        val library = data.resolve("library").apply { mkdirs() }
        val tasks = List(8) { i ->
            val song = Song("dawn", "s$i", "离线任务 ${i + 1}", "验收歌手",
                cover = "https://fixture.example.org/s$i", accountId = account, installation = installation)
            val download = Download(UUID.randomUUID().toString(), song, DownloadStatus.PAUSED, 1024, 4096)
            Task(download, Selection("lossless"), library.path)
        }
        // Unlinked rows model a restored collection without touching music files.
        val entries = List(20_000) { i ->
            val title = if (i == 0) "本地验收 · 长篇连播与特别收录的现场演奏会（完整录音版）" else "本地验收 · 第 ${i + 1} 首"
            val length = when (i) { 0 -> 4_502_000L; 1 -> 0L; else -> 208_000L }
            Entry(Song("local", "local-$i", title, "本地乐队", "现场合奏", length), "", 0, 0, false)
        }
        val catalog = Catalog(CollectionState(), entries = entries, tasks = tasks)
        library.resolve("catalog.json").writeText(catalog.json().toString())
    }

    private fun install(host:PluginHost,id:String,art:File) {
        val dawn = id == "dawn"
        val name = if (dawn) "朝雾 · 测试源" else "暮色 · 测试源"
        val recommendations = if (dawn)
            "'recommendations@1':{getDailySongs:async()=>songs,getRecommendedCollections:async()=>lists,getRecommendedSongs:async()=>songs.slice(3)},"
        else "'coda.browse@1':{getNewAlbums:async()=>albums}," +
            "'recommendations@1':{getRecommendedCollections:async()=>lists.slice(5)},"
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { out ->
            fun file(path:String, text:String) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            file("plugin.json","""{"id":"$id","name":"$name","coda":1,"version":"1.0.0","main":"main.js",
              "permissions":[],"hosts":[],"sources":[{"id":"$id","name":"$name","requires":["catalog@1","auth@1",
              "lyrics@1","playback.audio@1","search@1","recommendations@1","coda.browse@1","coda.comments@1","coda.cloud@1","mutations@1","library@1"]}]}""")
            file("main.js","""
            module.exports.activate = c => {
              const names = '风经过海岸|今天的云|南方来信|薄荷汽水|雨后花园|午后四点|旧书与猫|银河列车|穿过松林|灯塔以北|向晚|夜航'.split('|');
              const artists = '林遥|浅川|白日梦乐队|孟禾|慢行计划|渡口'.split('|');
              const art = id => 'https://fixture.example.org/' + id;
              const albums = '迟来的春天|湖上日出|南岸公路|空中花园|远行手记|夏日回声|半岛微光|山谷来信'.split('|')
                .map((name,i)=>({id:'a'+i,name,coverUrl:art('a'+i),artist:artists[i%6],trackCount:12}));
              const songs = names.map((title,i)=>({id:'s'+i,title,artists:[{name:artists[i%6],id:'artist'+i%6}],
                album:albums[i%8],coverUrl:art('s'+i),durationMs:171000+i*7000}));
              const lists = '沿海公路 · 向风出发|落日之前的蓝调|城市漫游指南|给周末的爵士|雨声与钢琴|慢速生活练习|山间清风|夜晚的书房|一封夏日来信'.split('|')
                .map((name,i)=>({id:'p'+i,name,coverUrl:art('p'+i),creatorName:artists[(i+1)%6],trackCount:12}));
              const owned = ['通勤路上','晚间电台','旅行收藏'].map((name,i)=>({...lists[i],name,id:'u'+i,
                ownerId:'listener',isOwned:true,tracks:songs.slice(i+1,i+4),trackCount:3}));
              let liked = songs.slice(1,3);
              const threads = {};
              const comments = song => threads[song.id] || (threads[song.id]=[
                ['山茶','前奏响起的时候，想起了在海边等第一班车的清晨。',318],
                ['听潮','耳机里那段很轻的吉他和弦，好像海浪一层一层退回去。',162],
                ['青柠','第一次听是在回家的列车上，窗外正好是落日。',92],
                ['渡鸦','好适合傍晚散步，已经放进旅行歌单了。',65],
                ['雨停了','今天又绕着公园走了一圈。',34]
              ].map(([nickname,content,likedCount],i)=>({id:'c'+i,user:{nickname,id:'r'+i},content,likedCount,time:Date.now()-7200000*(i+1)})));
              c.sources.register({id:'$id',capabilities:{
                $recommendations
                'auth@1':{restoreSession:async()=>{},validate:async()=> 'valid',
                    getMembership:async()=>({isMember:true,name:'音乐会员'})},
                'lyrics@1':{getLyrics:async()=>({lrc:'[00:00.00]风经过海岸\n[00:04.00]穿过晨雾里沉睡的街巷\n[00:09.00]我听见海浪的回声\n[00:15.00]慢慢靠近远处的灯塔\n[00:22.00]天边的云亮了起来\n[00:29.00]风经过海岸\n[00:34.00]我向清晨道一声早安'})},
                'playback.audio@1':{qualities:['standard','exhigh','lossless'],getAudioSource:async()=>null},
                'search@1':{
                  searchSongs:async (q,limit,offset)=>{
                    if(q==='分页') {
                      const edition = tag=>songs.map(s=>({...s,id:tag+s.id,title:tag+' · '+s.title}));
                      if(offset===0) return {items:[...songs,...edition('清晨')],hasMore:true};
                      if(offset===24||offset===37) return {items:[songs[0],...edition('傍晚')],hasMore:true};
                      throw Error('Unexpected search offset: '+offset);
                    }
                    return {items:q==='合辑'?songs:songs.filter(s=>q.includes(s.title)||s.title.includes(q)),hasMore:false};
                  },
                  searchArtists:async q=>({items:q==='合辑'?artists.map((name,i)=>({id:'artist'+i,name,coverUrl:art('artist'+i)})):[],hasMore:false}),
                  searchAlbums:async q=>({items:q==='合辑'?albums:[],hasMore:false})
                },
                'catalog@1':{getPlaylistDetail:async p=>({playlist:p,songs:owned.find(x=>x.id===p.id)?.tracks || songs}),
                  getAlbumDetail:async a=>({album:{...a,releaseDate:1717243200000},songs}),
                  getArtistDetail:async a=>({artist:{...a,songCount:12,albumCount:8,coverUrl:art(a.id)},songs}),
                  getArtistAlbums:async()=>({items:albums,hasMore:false}),getSimilarSongs:async s=>songs.filter(x=>x.id!==s.id)},
                'library@1':{getLikedSongs:async()=>liked,getUserPlaylists:async()=>owned,getUserAlbums:async()=>albums,
                  getFollowedArtists:async()=>artists.map((name,i)=>({id:'artist'+i,name,coverUrl:art('artist'+i)})),
                  getRecentSongs:async limit=>songs.slice(0,limit)},
                'mutations@1':{likeSong:async(s,on)=>{liked=liked.filter(v=>v.id!==s.id);if(on)liked.unshift(s)},
                  updatePlaylistTracks:async(p,tracks,add)=>{let list=owned.find(x=>x.id===p.id);
                    list.tracks=list.tracks.filter(v=>!tracks.some(t=>t.id===v.id));if(add)list.tracks.push(...tracks);list.trackCount=list.tracks.length},
                  createPlaylist:async name=>{let p={id:'u'+owned.length,name,ownerId:'listener',tracks:[],trackCount:0};owned.push(p);return p}},
                'coda.cloud@1':{deleteCloudTrack:async()=>{throw new Error('unexpected write')},
                  getCloudTracks:async()=>({size:1073741824,maxSize:10737418240,
                  items:[{fileName:'未识别的录音.flac',cloudId:100},...songs.map((song,i)=>({song,cloudId:200+i}))]})},
                'coda.comments@1':{getComments:async s=>({comments:comments(s),hasMore:false}),
                  likeComment:async(s,id,on)=>{let v=comments(s).find(x=>x.id===id);if(!!v.liked!==on)v.likedCount+=on?1:-1;v.liked=on},
                  postComment:async(s,content)=>{comments(s).unshift({id:String(Date.now()),user:{id:'listener',nickname:'验收听众'},content,time:Date.now(),likedCount:0})},
                  deleteComment:async(s,id)=>{threads[s.id]=comments(s).filter(x=>x.id!==id)}}
              }})
            }
            """)
        }
        val stage = (host.packages.inspect(zip.toByteArray().inputStream(),"$id.codaplugin") as PluginImport.Bundle).staged
        host.install(stage,PluginGrants())
        host.saveLogin(id,account,"验收听众",null,"""{"userid":"listener","token":"fictional"}""")
        val record = host.list().single { it.id == id }
        for ((prefix,kind) in listOf("s" to "song","s" to "cloud","p" to "PLAYLIST","a" to "ALBUM","artist" to "ARTIST","u" to "PLAYLIST")) {
            repeat(when(prefix) { "s"->12; "u"->3; else->9 }) { i ->
                val key = "$prefix$i"
                val url = "https://fixture.example.org/" + (if(prefix=="u") "p$i" else key)
                val song = Song(id,key,key,kind=kind,accountId=account,cover=url)
                for (enabled in listOf(false,true))
                    cover(art.resolve(artworkCacheKey(record,song,enabled)+".jpg"),i+prefix.first().code + if(dawn) 0 else 3)
            }
        }
    }

    // Original geometric cover illustrations, seeded by item id.
    private fun cover(file:File,n:Int) {
        val image = BufferedImage(480,480,BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON)
        val hue = ((n*0.618)%1).toFloat()
        fun color(h:Float,s:Float,b:Float) = Color.getHSBColor(hue+h,s,b)
        g.paint = GradientPaint(0f,0f,color(0f,.72f,.62f),240f,400f,color(.19f,.35f,1f))
        g.fillRect(0,0,480,480)
        g.color = Color(255,240,208,230)
        val x=45+n*53%240
        g.fillOval(x,52+n*29%104,162,162)
        for (row in 0..5) {
            g.color = color(row*.018f-.04f,.51f+row*.05f,.69f-row*.097f)
            for (i in 0..479) {
                val y = (222+row*42+42*sin(i*.011+n+row*2)+17*sin(i*.025+row+n*.7)).toInt()
                g.drawLine(i,y,i,480)
            }
        }
        g.dispose()
        ImageIO.write(image,"jpg",file)
    }
}
