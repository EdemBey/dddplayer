package top.rootu.dddplayer.disc;

/** See DiscMenuEngine.Listener. */
oneway interface IDiscMenuListener {
    void onFailed(int reason);
    void onPicture();
    void onPart(int part, boolean cut);
    void onDrain(int part);
    void onStill(boolean paused);
    void onFilm(int playlist, boolean isMain, long startMs, int audioPid, int subtitlePid);
}
