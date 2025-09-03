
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import se.michaelthelin.spotify.SpotifyApi;
import se.michaelthelin.spotify.exceptions.SpotifyWebApiException;
import se.michaelthelin.spotify.model_objects.specification.ArtistSimplified;
import se.michaelthelin.spotify.model_objects.specification.Paging;
import se.michaelthelin.spotify.model_objects.specification.Playlist;
import se.michaelthelin.spotify.model_objects.specification.PlaylistTrack;
import se.michaelthelin.spotify.model_objects.specification.Track;
import se.michaelthelin.spotify.model_objects.credentials.ClientCredentials;
import se.michaelthelin.spotify.requests.authorization.client_credentials.ClientCredentialsRequest;
import se.michaelthelin.spotify.requests.data.playlists.GetPlaylistRequest;
import se.michaelthelin.spotify.requests.data.tracks.GetTrackRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

  @Autowired
  private ProgressWebSocketHandler progressHandler;

  public ShareLinkController(SpotifyApi spotifyApi) {
    this.spotifyApi = spotifyApi;
  }

  @PostMapping("/share-link")
  public ResponseEntity<List<TrackInfo>> handleSharedLink(@RequestBody Link link) {
    try {
      String linkUrl = link.getLink();
      List<TrackInfo> trackInfos = collectTrackInfos(linkUrl);
      if (trackInfos.isEmpty()) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
      }
      return ResponseEntity.ok(trackInfos);
    } catch (Exception e) {
      e.printStackTrace();
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
    }
  }

  @PostMapping("/submit-selections")
  public ResponseEntity<Map<String, String>> submitSelections(@RequestBody Selections selections) {
    String taskId = UUID.randomUUID().toString();
    new Thread(() -> processSelections(selections, taskId)).start();
    Map<String, String> response = new HashMap<>();
    response.put("taskId", taskId);
    return ResponseEntity.ok(response);
  }

  private List<TrackInfo> collectTrackInfos(String linkUrl) throws Exception {
    List<TrackInfo> trackInfos = new ArrayList<>();
    String type = detectType(linkUrl);
    if (type.equals("spotify_track")) {
      String id = extractSpotifyTrackId(linkUrl);
      Track track = getTrack(id);
      if (track != null) {
        Metadata md = toMetadata(track);
        List<Variant> vars = searchYoutubeVariants(md.getTitle(), md.getArtist());
        trackInfos.add(new TrackInfo(md, vars));
      }
    } else if (type.equals("spotify_playlist")) {
      String id = extractSpotifyPlaylistId(linkUrl);
      authenticate();
      GetPlaylistRequest getPlaylistRequest = spotifyApi.getPlaylist(id).build();
      Playlist playlist = getPlaylistRequest.execute();
      Paging<PlaylistTrack> items = playlist.getTracks();
      for (PlaylistTrack pt : items.getItems()) {
        Track track = (Track) pt.getTrack();
        Metadata md = toMetadata(track);
        List<Variant> vars = searchYoutubeVariants(md.getTitle(), md.getArtist());
        trackInfos.add(new TrackInfo(md, vars));
      }
    } else if (type.equals("youtube")) {
      List<JSONObject> entries = getYoutubeEntries(linkUrl);
      for (JSONObject entry : entries) {
        Metadata md = extractMetadataFromYoutube(entry);
        List<Variant> vars = searchYoutubeVariants(md.getTitle(), md.getArtist());
        Variant orig = toVariant(entry);
        if (!vars.stream().anyMatch(v -> v.getId().equals(orig.getId()))) {
          vars.add(0, orig);
        }
        vars.sort(Comparator.comparingLong(Variant::getViews).reversed());
        trackInfos.add(new TrackInfo(md, vars));
      }
    }
    return trackInfos;
  }

  private void processSelections(Selections selections, String taskId) {
    try {
      int total = selections.getSelections().size();
      int current = 0;
      for (Selection sel : selections.getSelections()) {
        current++;
        progressHandler.sendProgress(taskId, "Starting download " + current + "/" + total + ": " + sel.getMetadata().getTitle());
        boolean exists = searchTrackInMa(sel.getMetadata().getTitle(), sel.getMetadata().getArtist());
        if (exists) {
          progressHandler.sendProgress(taskId, "Skipped " + current + "/" + total + ": Already exists");
          continue;
        }
        UUID uniqueFileName = UUID.randomUUID();
        Path downloadPath = downloadAudioWithProgress(sel.getVariant().getUrl(), uniqueFileName, taskId, current, total);
        AudioFile audioFile = AudioFileIO.read(downloadPath.toFile());
        Tag tag = audioFile.getTagOrCreateAndSetDefault();
        tag.setField(FieldKey.TITLE, sel.getMetadata().getTitle());
        tag.setField(FieldKey.ARTIST, sel.getMetadata().getArtist());
        if (!Strings.isBlank(sel.getMetadata().getAlbum())) {
          tag.setField(FieldKey.ALBUM, sel.getMetadata().getAlbum());
        }
        if (!Strings.isBlank(sel.getMetadata().getGenre())) {
          tag.setField(FieldKey.GENRE, sel.getMetadata().getGenre());
        }
        if (!Strings.isBlank(sel.getMetadata().getYear())) {
          tag.setField(FieldKey.YEAR, sel.getMetadata().getYear());
        }
        audioFile.commit();
        Path musicPath;
        if (Strings.isBlank(sel.getMetadata().getAlbum())) {
          musicPath = Paths.get(musicFolder, sel.getMetadata().getArtist(), sel.getMetadata().getTitle() + " - " + sel.getMetadata().getArtist() + ".mp3");
        } else {
          musicPath = Paths.get(musicFolder, sel.getMetadata().getArtist(), sel.getMetadata().getAlbum(), sel.getMetadata().getTitle() + " - " + sel.getMetadata().getArtist() + ".mp3");
        }
        Files.createDirectories(musicPath.getParent());
        Files.move(downloadPath, musicPath);
        progressHandler.sendProgress(taskId, "Added " + current + "/" + total + ": " + sel.getMetadata().getTitle());
      }
      triggerMaSync();
      progressHandler.sendProgress(taskId, "done:success");
    } catch (Exception e) {
      e.printStackTrace();
      progressHandler.sendProgress(taskId, "done:failure " + e.getMessage());
    }
  }

  private Path downloadAudioWithProgress(String url, UUID uniqueFileName, String taskId, int current, int total) throws Exception {
    String outputTemplate = downloadFolder + folderSeparator + uniqueFileName + ".%(ext)s";
    ProcessBuilder pb = new ProcessBuilder(
        locationYtDlp,
        "-x",
        "--embed-thumbnail", "--embed-metadata", "--xattrs",
        "--audio-format", "mp3",
        "--audio-quality", "0",
        "--ffmpeg-location", locationFFMpeg,
        "-o", outputTemplate,
        url
    );
    pb.redirectErrorStream(true);
    //pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
    Process process = pb.start();
    BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
    String line;
    double lastPerc = 0;
    Pattern pattern = Pattern.compile(".*?(\\d+\\.\\d+)%.*");
    while ((line = reader.readLine()) != null) {
      Matcher matcher = pattern.matcher(line);
      if (matcher.find()) {
        double perc = Double.parseDouble(matcher.group(1));
        if (perc >= lastPerc + 5 || perc == 100) {
          lastPerc = perc;
          progressHandler.sendProgress(taskId, "progress:" + perc + " track:" + current + "/" + total);
        }
      }
    }
    int exitCode = process.waitFor();
    if (exitCode != 0) {
      throw new RuntimeException("yt-dlp failed with exit code " + exitCode);
    }
    return Paths.get(downloadFolder, uniqueFileName + ".mp3");
  }

  private String detectType(String linkUrl) {
    if (linkUrl.contains("spotify.com/track")) {
      return "spotify_track";
    } else if (linkUrl.contains("spotify.com/playlist")) {
      return "spotify_playlist";
    } else if (linkUrl.contains("youtube.com") || linkUrl.contains("youtu.be")) {
      return "youtube";
    }
    return "unknown";
  }

  private String extractSpotifyPlaylistId(String link) {
    if (link.contains("/playlist/")) {
      return link.split("/playlist/")[1].split("\\?")[0];
    }
    return null;
  }

  private List<JSONObject> getYoutubeEntries(String linkUrl) throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder(locationYtDlp, "-j", "--ffmpeg-location", locationFFMpeg, linkUrl);
    pb.redirectErrorStream(true);
    //pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
    Process p = pb.start();
    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
    List<JSONObject> entries = new ArrayList<>();
    String line;
    while ((line = r.readLine()) != null) {
      //System.out.println(line);
      entries.add(new JSONObject(line));
    }
    p.waitFor();
    return entries;
  }

  private Metadata extractMetadataFromYoutube(JSONObject j) {
    Metadata md = new Metadata();
    String title = j.optString("title", "");
    md.setTitle(j.optString("track", title));
    md.setArtist(j.optString("artist", j.optString("uploader", "")));
    if (md.getTitle().contains("-")) {
      String[] parts = md.getTitle().split("-");
      if (parts.length >= 2) {
        md.setArtist(parts[0].trim());
        md.setTitle(parts[1].trim());
      }
    }
    md.setAlbum(j.optString("album", ""));
    md.setGenre(j.optString("genre", ""));
    md.setYear(j.optString("release_year", ""));
    return md;
  }

  private List<Variant> searchYoutubeVariants(String title, String artist) throws IOException, InterruptedException {
    String query = "ytsearch5:" + title + " " + artist + " audio";
    ProcessBuilder pb = new ProcessBuilder(locationYtDlp, "-j", "--ffmpeg-location", locationFFMpeg, query);
    pb.redirectErrorStream(true);
    //pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
    Process p = pb.start();
    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
    List<Variant> variants = new ArrayList<>();
    String line;
    while ((line = r.readLine()) != null) {
      //System.out.println(line);
      JSONObject j = new JSONObject(line);
      variants.add(toVariant(j));
    }
    p.waitFor();
    return variants;
  }

  private Variant toVariant(JSONObject j) {
    Variant v = new Variant();
    v.setId(j.getString("id"));
    v.setUrl("https://www.youtube.com/watch?v=" + v.getId());
    v.setTitle(j.optString("title", ""));
    v.setDuration(String.valueOf(j.optInt("duration", 0)));
    v.setViews(j.optLong("view_count", 0));
    v.setUploader(j.optString("uploader", ""));
    v.setUploadDate(j.optString("upload_date", ""));
    return v;
  }

  private Metadata toMetadata(Track track) {
    Metadata md = new Metadata();
    md.setTitle(track.getName());
    md.setArtist(Arrays.stream(track.getArtists()).map(ArtistSimplified::getName).collect(Collectors.joining(", ")));
    md.setAlbum(track.getAlbum().getName());
    md.setGenre(""); // Not available in Track object
    md.setYear(track.getAlbum().getReleaseDate());
    return md;
  }

  private String extractSpotifyTrackId(String link) {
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
    } catch (Exception e) {
      e.printStackTrace();
      return null;
    }
  }

  private boolean searchTrackInMa(String title, String artist) throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    boolean[] trackExists = {false};
    URI uri = new URI(maWebsocketUrl);
    WebSocketClient client = new WebSocketClient(uri) {
      @Override
      public void onOpen(ServerHandshake handshakedata) {
        JSONObject command = new JSONObject();
        command.put("command", "music/search");
        command.put("message_id", UUID.randomUUID().toString());
        JSONObject args = new JSONObject();
        args.put("search_query", title + " " + artist);
        args.put("media_types", new JSONArray().put("track"));
        command.put("args", args);
        send(command.toString());
      }

      @Override
      public void onMessage(String message) {
        JSONObject response = new JSONObject(message);
        if (response.has("result") && !response.isNull("result")) {
          JSONObject result = response.getJSONObject("result");
          if (result.has("tracks")) {
            JSONArray tracks = result.getJSONArray("tracks");
            for (int i = 0; i < tracks.length(); i++) {
              JSONObject track = tracks.getJSONObject(i);
              String trackTitle = track.optString("name", "").toLowerCase();
              JSONArray artistsArray = track.optJSONArray("artists");
              String trackArtist = artistsArray != null && artistsArray.length() > 0 ? artistsArray.getJSONObject(0).optString("name", "").toLowerCase() : "";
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
    latch.await();
    return trackExists[0];
  }

  private void triggerMaSync() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    URI uri = new URI(maWebsocketUrl);
    WebSocketClient client = new WebSocketClient(uri) {
      @Override
      public void onOpen(ServerHandshake handshakedata) {
        JSONObject command = new JSONObject();
        command.put("command", "music/sync");
        command.put("message_id", UUID.randomUUID().toString());
        JSONObject args = new JSONObject();
        args.put("providers", new JSONArray().put(providerId));
        command.put("args", args);
        send(command.toString());
        close();
        latch.countDown();
      }

      @Override
      public void onMessage(String message) {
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
    latch.await();
  }

  private void addToPlaylist(String filePath) {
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
}
