package com.joaolino.sharelink;

import lombok.Data;

@Data
public class Variant {
  private String id;
  private String url;
  private String title;
  private String duration;
  private long views;
  private String uploader;
  private String uploadDate;
}
