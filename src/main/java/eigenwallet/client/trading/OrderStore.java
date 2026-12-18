package eigenwallet.client.trading;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import eigenwallet.client.EigenwalletException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Keeps orders in a JSON file so they survive restarts of your program. */
public class OrderStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path file;
    private final Map<UUID, Order> orders = new LinkedHashMap<>();

    public OrderStore(Path file) {
        this.file = file;
        load();
    }

    public synchronized List<Order> all() {
        return new ArrayList<>(orders.values());
    }

    public synchronized Optional<Order> get(UUID id) {
        return Optional.ofNullable(orders.get(id));
    }

    public synchronized void save(Order order) {
        orders.put(order.getId(), order);
        flush();
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<Order> list = MAPPER.readValue(file.toFile(), new TypeReference<List<Order>>() { });
            for (Order o : list) {
                orders.put(o.getId(), o);
            }
        } catch (IOException e) {
            throw new EigenwalletException("Cannot read order store " + file, e);
        }
    }

    private void flush() {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            MAPPER.writeValue(tmp.toFile(), new ArrayList<>(orders.values()));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new EigenwalletException("Cannot write order store " + file, e);
        }
    }
}
