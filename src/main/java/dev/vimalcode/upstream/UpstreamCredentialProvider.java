package dev.vimalcode.upstream;
import java.io.IOException;

public interface UpstreamCredentialProvider { String bearerToken() throws IOException; }
