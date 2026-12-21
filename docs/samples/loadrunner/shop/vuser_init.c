vuser_init()
{
	web_set_user("svc", "pw", "www.shop.io:443");
	web_add_auto_header("Accept", "application/json");
	web_add_cookie("lang=en; DOMAIN=www.shop.io");

	lr_start_transaction("login");

	web_reg_save_param("token",
		"LB=\"access_token\":\"",
		"RB=\"",
		"Ord=1",
		"Search=Body",
		LAST);

	web_submit_data("login",
		"Action=https://www.shop.io/api/login",
		"Method=POST",
		"EncType=application/x-www-form-urlencoded",
		"RecContentType=application/json",
		"Referer=https://www.shop.io/",
		"Snapshot=t1.inf",
		"Mode=HTTP",
		ITEMDATA,
		"Name=user", "Value={username}", ENDITEM,
		"Name=password", "Value=p@ss word", ENDITEM,
		LAST);

	lr_end_transaction("login", LR_AUTO);
	return 0;
}
