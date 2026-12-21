// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

val sections = linkedMapOf(
    "getHomeFeed" to "为你推荐", "getDailySongs" to "每日歌曲", "getRecommendedSongs" to "推荐歌曲",
    "getPersonalFm" to "私人电台", "getRecommendedCollections" to "推荐歌单",
    "getListeningScenes" to "听歌场景", "getHomeSongs" to "新歌速递", "getToplists" to "排行榜",
    "getShelves" to "探索", "getNewAlbums" to "新碟上架", "getTopArtists" to "热门歌手",
    "getCategoryPlaylists" to "分类歌单", "getHighQualityPlaylists" to "精品歌单",
    "getDailyCollections" to "每日歌单", "getRadarPlaylists" to "雷达歌单",
    "getUserPlaylists" to "我的歌单", "getLikedSongs" to "喜欢的音乐", "getUserAlbums" to "收藏专辑",
    "getFollowedArtists" to "关注的歌手", "getRecentSongs" to "最近播放",
    "getCloudTracks" to "音乐云盘", "getPlayRanking" to "听歌排行",
    "getListeningRank" to "听歌统计", "getProfileStatistics" to "个人统计",
)

internal val commands = buildMap<String,String> {
    fun members(cap: String, names: String) = names.split(' ').forEach { put(it, "$cap@1") }
    members("search", "searchSongs searchAlbums searchPlaylists searchArtists suggestions")
    members("songs", "getSongs")
    members("playback.audio", "getAudioSource getDownloadSource qualityOptions")
    members("library", "getUserPlaylists getLikedSongs getUserAlbums getFollowedArtists getRecentSongs")
    members("catalog", "getPlaylistDetail getAlbumDetail getArtistDetail getArtistAlbums getSimilarArtists getSimilarSongs getArtistTracks getArtistAliases getPlaylistCover")
    members("recommendations", "getDailySongs getRecommendedSongs getPersonalFm getRecommendedCollections dislikeSong getIntelligenceList")
    members("explore", "getShelves getSectionItems")
    members("coda.home", "getHomeFeed getHomeSongs getListeningScenes getSceneFeed")
    members("coda.charts", "getToplists getToplistPreview")
    members("coda.browse", "getNewAlbums getTopArtists getCategoryPlaylists getHighQualityPlaylists getDailyCollections getRadarPlaylists")
    members("coda.cloud", "getCloudTracks uploadCloudFile deleteCloudTrack")
    members("coda.stats", "getPlayRanking getListeningRank getProfileStatistics")
    members("coda.comments", "getComments postComment likeComment deleteComment")
    members("lyrics", "getLyrics")
    members("mutations", "likeSong createPlaylist deletePlaylist renamePlaylist updatePlaylistTracks subscribePlaylist subscribeAlbum isAlbumSubscribed followArtist isArtistFollowed")
    members("auth", "createQr checkLogin cancelQr sendSmsCode smsLogin webLogin cancelLogin restoreSession refreshSession logout revoke getProfile validate getMembership")
    members("reports", "recentPlay reportPlayback")
}
