import json
import random
import time
import uuid

from locust import HttpUser, SequentialTaskSet, TaskSet, task, between, constant

BASE_HEADERS = {"Accept": "application/json", "X-Client": "locust"}


class Browse(TaskSet):
    @task
    def list_items(self):
        self.client.get("/items", params={"page": 1, "sort": "name asc", "tag": ["a", "b"]},
                        name="List items")

    @task
    def item_detail(self):
        item_id = random.randint(1, 50)
        self.client.get(f"/items/{item_id}", headers=BASE_HEADERS)


class ShopUser(HttpUser):
    host = "https://shop.example.com"
    wait_time = constant(2)
    tasks = [Browse]

    def on_start(self):
        resp = self.client.post("/auth/login", json={"user": "admin", "password": "s3cret"})
        self.token = resp.json()["access_token"]
        self.client.headers.update({"Authorization": "Bearer " + self.token})

    @task(3)
    def update_profile(self):
        payload = {"name": "Jane", "tags": ["x", "y"], "active": True, "score": 1.5}
        self.client.put("/profile/42", data=json.dumps(payload),
                        headers={"Content-Type": "application/json"})
        self.client.patch("/profile/42", json={"email": "j@x.io"})

    @task
    def checkout(self):
        self.client.post("/checkout", data={"card": "4111", "note": "a b&c"})
        with self.client.delete("/cart/7", catch_response=True) as response:
            if response.status_code != 204:
                response.failure("unexpected status")
        self.client.request("OPTIONS", "/health")
        self.client.head("/health", auth=("user", "pw"))
        time.sleep(1)
        self.client.get("https://other.example.org/ping", cookies={"sid": "abc"})
        self.client.get("/orders/%s" % uuid.uuid4())
