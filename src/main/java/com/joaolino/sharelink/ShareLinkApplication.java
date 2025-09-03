package com.joaolino.sharelink;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import se.michaelthelin.spotify.SpotifyApi;

@SpringBootApplication
public class ShareLinkApplication {

  @Value("${spotify.client.id}")
  private String spotifyClientId;

  @Value("${spotify.client.secret}")
  private String spotifyClientSecret;

  @Bean
  public SpotifyApi spotifyApi() {
    return new SpotifyApi.Builder()
        .setClientId(spotifyClientId)
        .setClientSecret(spotifyClientSecret)
        .build();
  }

  public static void main(String[] args) {
    SpringApplication.run(ShareLinkApplication.class, args);
  }
}
