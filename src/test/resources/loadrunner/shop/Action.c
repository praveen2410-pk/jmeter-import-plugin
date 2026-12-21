Action()
{
	lr_think_time(3);
	lr_start_transaction("browse");

	web_url("Home",
		"URL=https://www.shop.io/",
		"TargetFrame=",
		"Resource=0",
		"RecContentType=text/html",
		"Referer=",
		"Snapshot=t2.inf",
		"Mode=HTML",
		EXTRARES,
		"Url=https://cdn.shop.io/app.js", ENDITEM,
		LAST);

	web_add_header("X-Trace", "abc");

	web_custom_request("update profile",
		"URL=https://www.shop.io/api/profile/{userId}?v=2&lang=en",
		"Method=PUT",
		"Body={\"name\":\"Jane\",\"token\":\"{token}\"}",
		"EncType=application/json",
		"Mode=HTTP",
		LAST);

	lr_end_transaction("browse", LR_AUTO);

	if (atoi(lr_eval_string("{count}")) > 1) {
		web_url("Extra", "URL=https://www.shop.io/extra", "Mode=HTML", LAST);
	}

	web_link("Next", "Text=Next page", "Snapshot=t9.inf", LAST);

	web_reg_save_param_json("ParamName=orderId", "QueryString=$.id", LAST);

	web_custom_request("create order",
		"URL=https://www.shop.io/api/orders",
		"Method=POST",
		"Body={\"id\":1}",
		"Mode=HTTP",
		LAST);

	web_rest("ping",
		"URL=https://www.shop.io/ping",
		"Method=HEAD",
		HEADERS,
		"Name=X-A", "Value=1",
		ENDHEADER,
		LAST);

	return 0;
}
