package sample.order;
// 查询商品 🧭
public class OrderLookup {
  public void load(ProductClient client, long id) {
    client.find(id); client.find(id);
  }
}
