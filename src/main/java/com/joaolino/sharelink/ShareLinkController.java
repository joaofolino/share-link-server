package com.joaolino.sharelink;

import org.apache.hc.core5.http.ParseException;
import org.apache.logging.log4j.util.Strings;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import se.michaelthelin.spotify.SpotifyApi;
import se.michaelthelin.spotify.exceptions.SpotifyWebApiException;
import se.michaelthelin.spotify.model_objects.credentials.ClientCredentials;
import se.michaelthelin.spotify.model_objects.specification.ArtistSimplified;
import se.michaelthelin.spotify.model_objects.specification.Track;
import se.michaelthelin.spotify.requests.authorization.client_credentials.ClientCredentialsRequest;
import se.michaelthelin.spotify.requests.data.tracks.GetTrackRequest;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api")
public class ShareLinkController {
  private final RestTemplate restTemplate = new RestTemplate();

  @Value("${location.ffmpeg:/usr/bin/ffmpeg}") // Configure in application.properties
  private String locationFFMpeg;

  @Value("${location.yt-dlp:/usr/bin/yt-dlp}") // Configure in application.properties
  private String locationYtDlp;

  @Value("${download.folder:/data/download}") // Configure in application.properties
  private String downloadFolder;

  @Value("${music.folder:/data/music}") // Configure in application.properties
  private String musicFolder;

  @Value("${folder.separator:/}") // Configure in application.properties
  private String folderSeparator;

  @Value("${home.assistant.url:http://10.0.0.120:8123}")
  private String haUrl;

  @Value("${home.assistant.token}") // Long-lived HA token
  private String haToken;

  @Value("${ma.websocket.url:ws://10.0.0.120:8095/ws}")
  private String maWebsocketUrl;

  @Value("${ma.filesystem.provider-id:filesystem_samba_music}")
  private String providerId;

  private final SpotifyApi spotifyApi;

  public ShareLinkController(SpotifyApi spotifyApi) {
    this.spotifyApi = spotifyApi;
  }

  @PostMapping("/share-link")
  public ResponseEntity<String> handleSharedLink(@RequestBody Link link) {
    try {
      String linkUrl = link.getLink();
      UUID uniqueFileName = UUID.randomUUID();

      // Step 1: Download the audio file
      Path downloadPath;
      if (linkUrl.contains("spotify.com")) {
        downloadPath = downloadSpotifyAudio(linkUrl, uniqueFileName);
      } else {
        downloadPath = downloadAudio(linkUrl, uniqueFileName); // YouTube/SoundCloud
      }

      // Step 2: Extract Metadata
      AudioFile downloadFile = AudioFileIO.read(downloadPath.toFile());
      Tag tag = downloadFile.getTag();
      String title = tag.getFirst(FieldKey.TITLE);
      String[] titleAndArtist = title.replace(" -", "-").replace("- ", "-").split("-");
      String artist;
      if (titleAndArtist.length == 2) {
        artist = titleAndArtist[0];
        title = titleAndArtist[1];

        tag.setField(FieldKey.ARTIST, artist);
        tag.setField(FieldKey.TITLE, title);
        downloadFile.setTag(tag);
        downloadFile.commit();
      } else {
        artist = tag.getFirst(FieldKey.ARTIST);
      }
      String album = tag.getFirst(FieldKey.ALBUM);
      String genre = tag.getFirst(FieldKey.GENRE);
      String year = tag.getFirst(FieldKey.YEAR);

      // Step 3: Check if track exists in Music Assistant
      boolean trackExists = searchTrackInMa(title, artist);
      if (trackExists) {
        Files.deleteIfExists(downloadPath); // Clean up downloaded file
        return ResponseEntity.ok("Track already exists in Music Assistant library. Import skipped.");
      }

      // Step 4: Save to Music Assistant folder
      Path musicPath;
      if (Strings.isBlank(album)) {
        musicPath = Paths.get(musicFolder, artist, title + " - " + artist + ".mp3");
      } else {
        musicPath = Paths.get(musicFolder, artist, album, title + " - " + artist + ".mp3");
      }
      Files.createDirectories(musicPath.getParent());
      Files.move(downloadPath, musicPath);

      // Step 5: Trigger Music Assistant sync
      triggerMaSync();

      // Step 5: Add to Music Assistant's "Special Share" playlist
      //addToPlaylist(musicPath.toString());

      return ResponseEntity.ok("Link processed successfully");
    } catch (Exception e) {
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .body("Error processing link: " + e.getMessage());
    }
  }

  private Path downloadAudio(String link, UUID uniqueFileName) throws Exception {
    int exitCode = downloadMusicFromYoutube(link, uniqueFileName);
    if (exitCode != 0) {
      throw new RuntimeException("yt-dlp failed with exit code " + exitCode);
    }
    // Assume the file is saved; yt-dlp names it based on the template
    return Paths.get(downloadFolder, uniqueFileName + ".mp3"); // Simplified; parse actual filename if needed
  }

  private int downloadMusicFromYoutube(String searchQuery, UUID uniqueFileName) throws IOException, InterruptedException {
    String outputTemplate = downloadFolder + folderSeparator + uniqueFileName + ".%(ext)s";
    // Ensure yt-dlp is installed on the server
    ProcessBuilder pb = new ProcessBuilder(
        locationYtDlp,
        "-x", // Extract audio
        "--embed-thumbnail", "--embed-metadata", "--xattrs",
        "--audio-format", "mp3",
        "--audio-quality", "0",
        "--ffmpeg-location", locationFFMpeg,
        "-o", outputTemplate,
        searchQuery
    );
    pb.redirectErrorStream(true);
    pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
    Process process = pb.start();
    int exitCode = process.waitFor();
    return exitCode;
  }

  private Path downloadSpotifyAudio(String link, UUID uniqueFileName) throws Exception {
    // Extract Spotify track ID from URL
    String trackId = extractSpotifyTrackId(link);
    if (trackId == null) {
      throw new RuntimeException("Invalid Spotify URL");
    }

    Track track = getTrack(trackId);
    String title = track.getName();
    String artist = Arrays.stream(track.getArtists())
        .map(ArtistSimplified::getName)
        .collect(Collectors.joining(", "));

    // Construct YouTube search query
    String searchQuery = String.format("ytsearch:%s %s", artist, title);

    // Download using yt-dlp
    return downloadAudio(searchQuery, uniqueFileName);
  }

  private String extractSpotifyTrackId(String link) {
    // Example: https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT
    if (link.contains("/track/")) {
      return link.split("/track/")[1].split("\\?")[0];
    }
    return null;
  }

  private void authenticate() throws IOException, SpotifyWebApiException, ParseException {
    ClientCredentialsRequest clientCredentialsRequest = spotifyApi.clientCredentials().build();
    ClientCredentials clientCredentials = clientCredentialsRequest.execute();
    spotifyApi.setAccessToken(clientCredentials.getAccessToken());
  }

  private Track getTrack(String trackId) {
    try {
      authenticate();
      GetTrackRequest getTrackRequest = spotifyApi.getTrack(trackId).build();
      return getTrackRequest.execute();
    } catch (IOException | SpotifyWebApiException | ParseException e) {
      return null;
    }
  }

  private void addToPlaylist(String filePath) {
    // Call Home Assistant API to trigger Music Assistant service
    String url = haUrl + "/api/services/music_assistant/add_to_playlist";
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(haToken);
    headers.setContentType(MediaType.APPLICATION_JSON);

    Map<String, Object> payload = new HashMap<>();
    payload.put("playlist_id", "special_share");
    payload.put("uri", "file://" + filePath);

    HttpEntity<Map<String, Object>> request = new HttpEntity<>(payload, headers);
    restTemplate.postForEntity(url, request, String.class);
  }


  private boolean searchTrackInMa(String title, String artist) throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    boolean[] trackExists = {false};
    URI uri = new URI(maWebsocketUrl);
    WebSocketClient client = new WebSocketClient(uri) {
      @Override
      public void onOpen(ServerHandshake handshakedata) {
        // Send search command
        JSONObject command = new JSONObject();
        //command.put("type", "command");
        command.put("command", "music/search");
        command.put("message_id", UUID.randomUUID().toString());
        JSONObject args = new JSONObject();
        args.put("search_query", title + " " + artist);
        args.put("media_types", new String[]{"track"});
        command.put("args", args);
        send(command.toString());
      }

      @Override
      public void onMessage(String message) {
        // Parse response for matching tracks
        JSONObject response = new JSONObject(message);
        if (response.has("result") && !response.isNull("result")) {
          JSONObject result = response.getJSONObject("result");
          if (result.has("tracks")) {
            JSONArray tracks = result.getJSONArray("tracks");
            for (int i = 0; i < tracks.length(); i++) {
              JSONObject track = tracks.getJSONObject(i);
              String trackTitle = track.optString("name", "").toLowerCase();
              String trackArtist = track.optJSONArray("artists")
                  .optJSONObject(0)
                  .optString("name", "").toLowerCase();
              if (trackTitle.contains(title.toLowerCase()) && trackArtist.contains(artist.toLowerCase())) {
                trackExists[0] = true;
                break;
              }
            }
          }
        }
        close();
        latch.countDown();
      }

      @Override
      public void onClose(int code, String reason, boolean remote) {
        latch.countDown();
      }

      @Override
      public void onError(Exception ex) {
        ex.printStackTrace();
        latch.countDown();
      }
    };
    client.connectBlocking();
    latch.await(); // Wait for response
    return trackExists[0];
  }

  private void triggerMaSync() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    URI uri = new URI(maWebsocketUrl);
    WebSocketClient client = new WebSocketClient(uri) {
      @Override
      public void onOpen(ServerHandshake handshakedata) {
        // Send sync command (based on MA client patterns)
        JSONObject command = new JSONObject();
        //command.put("type", "command");
        command.put("command", "music/sync");
        //command.put("providers", new String[]{providerId}); // Trigger sync for filesystem provider
        command.put("message_id", UUID.randomUUID().toString());
        JSONObject args = new JSONObject();
        args.put("providers", new String[]{providerId});
        command.put("args", args);
        send(command.toString());
        // Close after sending (sync is fire-and-forget)
        close();
        latch.countDown();
      }

      @Override
      public void onMessage(String message) {
        // Optional: Handle response if needed
        System.out.println("Received: " + message);
      }

      @Override
      public void onClose(int code, String reason, boolean remote) {}

      @Override
      public void onError(Exception ex) {
        ex.printStackTrace();
      }
    };
    client.connectBlocking();
    latch.await(); // Wait for send
  }

  /*private void triggerMaSync() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    URI uri = new URI(maWebsocketUrl);
    WebSocketClient client = new WebSocketClient(uri) {
      @Override
      public void onOpen(ServerHandshake handshakedata) {
        // Send sync command (based on MA client patterns)
        JSONObject command = new JSONObject();
        command.put("type", "command");
        command.put("command", "music/sync_providers");
        command.put("providers", new String[]{providerId}); // Trigger sync for filesystem provider
        command.put("request_id", UUID.randomUUID().toString());
        send(command.toString());
        // Close after sending (sync is fire-and-forget)
        close();
        latch.countDown();
      }

      @Override
      public void onMessage(String message) {
        // Optional: Handle response if needed (e.g., success/error)
        System.out.println("Received: " + message);
      }

      @Override
      public void onClose(int code, String reason, boolean remote) {}

      @Override
      public void onError(Exception ex) {
        ex.printStackTrace();
      }
    };
    client.connectBlocking();
    latch.await(); // Wait for send
  }*/

}
