package com.osuserverlist.lazer.models;

public class BeatmapRecord {
    public int id;
    public int setId;
    public int status;
    public String md5 = "";
    public String artist = "";
    public String title = "";
    public String version = "";
    public String creator = "";
    public int totalLength;
    public int maxCombo;
    public int mode;
    public float bpm;
    public float cs;
    public float ar;
    public float od;
    public float hp;
    public float diff;
    public int plays;
    /** When it was changed last, in seconds since 1970, or 0. */
    public long lastUpdate;
}
