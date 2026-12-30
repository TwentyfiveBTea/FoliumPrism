package sample.order;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
@FeignClient(name="products", path="/products")
public interface ProductClient {
  @GetMapping("/{id}")
  String find(@PathVariable("id") long id);
}
