package app;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

record QueryExportDestination(Path path, String extension, String tableName) {
	private static final Set<String> EXTENSIONS = Set.of("csv", "json", "xml", "sql", "xlsx");

	static QueryExportDestination resolve(String value, Path cwd, String configuredRoots, ObjectMapper mapper) throws IOException {
		Path requested = Path.of(value);
		Path name = requested.getFileName();
		if (name == null || value.endsWith(requested.getFileSystem().getSeparator())) {
			throw new IOException("path must name an export file");
		}
		String basename = name.toString();
		int dot = basename.lastIndexOf('.');
		String extension = dot > 0 ? basename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
		if (!EXTENSIONS.contains(extension)) {
			throw new IOException("path must end in .csv, .json, .xml, .sql or .xlsx");
		}

		List<Path> roots = new ArrayList<>();
		roots.add(cwd.toRealPath());
		if (configuredRoots != null) {
			JsonNode entries = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
				.readTree(configuredRoots);
			if (entries == null || !entries.isArray()) {
				throw new IOException("POLYMR_FILE_ROOTS must be a JSON array");
			}
			int primaryCount = 0;
			for (JsonNode entry : entries) {
				if (!entry.path("path").isTextual() || !entry.path("primary").isBoolean()) {
					throw new IOException("POLYMR_FILE_ROOTS entries require path and primary");
				}
				Path root = Path.of(entry.path("path").textValue());
				if (!root.isAbsolute()) {
					throw new IOException("POLYMR_FILE_ROOTS paths must be absolute");
				}
				if (entry.path("primary").booleanValue()) primaryCount++;
				if (Files.isDirectory(root)) roots.add(root.toRealPath());
			}
			if (primaryCount != 1) throw new IOException("POLYMR_FILE_ROOTS requires exactly one primary root");
		}

		Path parent = cwd.resolve(requested).getParent().toRealPath();
		if (!Files.isDirectory(parent) || roots.stream().noneMatch(parent::startsWith)) {
			throw new IOException("path must be within cwd or a configured Polymr file root");
		}
		return new QueryExportDestination(parent.resolve(name), extension, basename.substring(0, dot));
	}

	QueryExportWriter.Summary write(Export export) throws Exception {
		try (var root = Files.newDirectoryStream(path.getRoot())) {
			if (!(root instanceof SecureDirectoryStream<Path> secure)) {
				throw new IOException("SQL exports require secure directory traversal support");
			}
			return writeInParent(secure, 0, export);
		}
	}

	private QueryExportWriter.Summary writeInParent(SecureDirectoryStream<Path> directory, int index, Export export) throws Exception {
		Path name = path.getName(index);
		if (index < path.getNameCount() - 1) {
			try (var child = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
				return writeInParent(child, index + 1, export);
			}
		}

		try {
			directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
			throw new FileAlreadyExistsException(name.toString(), null, "export destination already exists");
		}
		catch (NoSuchFileException absent) {
			System.getLogger(QueryExportDestination.class.getName()).log(System.Logger.Level.TRACE, "Export destination is absent", absent);
		}
		Path stage = path.getFileSystem().getPath(".sql-export-" + UUID.randomUUID() + ".tmp");
		var channel = directory.newByteChannel(stage, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
			PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		boolean published = false;
		try {
			QueryExportWriter.Summary summary;
			try (OutputStream output = Channels.newOutputStream(channel)) {
				summary = export.write(output);
			}
			// Both names are relative to the same open parent, not re-resolved by path.
			directory.move(stage, directory, name);
			published = true;
			return summary;
		}
		finally {
			if (!published) {
				try {
					directory.deleteFile(stage);
				}
				catch (IOException failure) {
					System.err.println("Could not remove SQL export staging file: " + failure);
				}
			}
		}
	}

	@FunctionalInterface
	interface Export {
		QueryExportWriter.Summary write(OutputStream output) throws Exception;
	}
}
