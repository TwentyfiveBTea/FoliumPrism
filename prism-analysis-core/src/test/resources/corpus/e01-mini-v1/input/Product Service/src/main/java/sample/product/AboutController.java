package sample.product;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
@Controller("aboutBean")
public class AboutController {
  @GetMapping("/about")
  public String about() { return "about"; }
}
