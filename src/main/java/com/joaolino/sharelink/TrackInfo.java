package com.joaolino.sharelink;

import lombok.Data;

import java.util.List;

@Data
public class TrackInfo {
  private Metadata metadata;
  private List<Variant> variants;

  public TrackInfo(Metadata metadata, List<Variant> variants) {
    this.metadata = metadata;
    this.variants = variants;
  }
}
